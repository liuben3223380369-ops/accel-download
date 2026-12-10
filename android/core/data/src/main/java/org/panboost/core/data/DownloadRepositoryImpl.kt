package org.panboost.core.data

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.workDataOf
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import org.panboost.core.domain.DownloadRepository
import org.panboost.core.domain.DownloadStatus
import org.panboost.core.domain.DownloadTask
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 下载仓库实现（第 2 周：WorkManager 队列）。
 *
 * - 任务唯一性：uniqueWork 名 = "download-{id}" + ExistingWorkPolicy
 *   .KEEP —— 重复 enqueue 同 id 不重复排队（第 3 周验收项
 *   "无重复排队"在本层落实）；retry 用 REPLACE 顶替失败任务
 * - v4.1.0：真实 URL 走 MultiThreadDownloadWorker（Range 分块
 *   并发 + part 断点续传 + 前台服务 dataSync——Android 14+ 长时
 *   Worker 规范，退后台不被冻结）
 * - 进度：WorkInfo.progress.bytes → DownloadTask.downloadedBytes
 *   （observeAll 的 Flow 由 WorkManager 状态流驱动，实时刷新）
 * - 持久化：WorkManager 自带队列持久化（进程死亡/重启后续跑），
 *   Kivy 时代"下载列表靠内存"的结构性缺陷就此消除
 */
@Singleton
class DownloadRepositoryImpl @Inject constructor(
    @ApplicationContext private val context: Context,
    private val history: DownloadHistoryStore,
    private val appLog: org.panboost.core.logging.AppLog,
    // v7.5.0：任务参数持久化（WorkInfo 不含 inputData——重试/恢复靠它）
    private val params: DownloadTaskParamsStore,
    // v0.15：全局下载偏好（线程数/渐进/突破保护），对所有入口统一下发
    private val prefs: DownloadPrefs,
) : DownloadRepository {

    private val workManager: WorkManager
        get() = WorkManager.getInstance(context)

    override fun enqueue(task: DownloadTask) {
        // v0.15：用全局偏好覆盖任务线程选择——修复"从网盘文件列表点下载
        // 时 UI 选择的线程数根本没传进去"的缺陷。所有入口一致生效。
        val effective = applyPrefs(task)
        params.put(effective.id, effective.toParams())
        val request = if (effective.url.startsWith("mock://")) {
            mockRequest(effective)
        } else {
            urlRequest(effective)
        }
        workManager.enqueueUniqueWork(
            uniqueName(effective.id),
            ExistingWorkPolicy.KEEP,
            request,
        )
    }

    /**
     * v0.15：全局偏好覆盖到任务。
     *
     * 只有一个例外：直链下载入口在 DownloadViewModel 里已把用户当场选的
     * 值写进 task.threadsChoice，且该值 == 当前 prefs（切换时即写回），
     * 所以统一用 prefs 覆盖不会冲突。重试时同样以当前偏好为准。
     */
    private fun applyPrefs(task: DownloadTask): DownloadTask =
        task.copy(threadsChoice = prefs.threadsChoice)

    private fun mockRequest(task: DownloadTask): OneTimeWorkRequest {
        val request = OneTimeWorkRequestBuilder<MockDownloadWorker>()
            .setInputData(
                workDataOf(
                    MockDownloadWorker.KEY_FILE_NAME to task.fileName,
                    MockDownloadWorker.KEY_MIME to task.mimeType,
                    MockDownloadWorker.KEY_TOTAL to task.totalBytes,
                )
            )
            .setConstraints(
                Constraints.Builder()
                    .setRequiresStorageNotLow(true)
                    .build()
            )
            .setBackoffCriteria(
                BackoffPolicy.EXPONENTIAL,
                BACKOFF_SECONDS,
                TimeUnit.SECONDS,
            )
            .addTag(TAG)
            // v7.8.0：把稳定任务 id 打进 tag——WorkInfo 能读到 tags，
            // 但读不到 inputData。有了它，任务还在排队（还没上报进度）
            // 时也能还原真实身份，进而查到参数、接上旧分片。
            .addTag(taskTag(task.id))
            .build()
        return request
    }

    /** 真实下载（v4.1.0：多线程分块 + 前台服务 dataSync）。 */
    private fun urlRequest(task: DownloadTask): OneTimeWorkRequest =
        OneTimeWorkRequestBuilder<MultiThreadDownloadWorker>()
            .setInputData(
                workDataOf(
                    MultiThreadDownloadWorker.KEY_URL to task.url,
                    MultiThreadDownloadWorker.KEY_URLS to task.extraUrls.toTypedArray(),
                    // v6.2.0：panKey 传 Worker 按 PanCatalog 动态算
                    // Cookie/Referer/UA（此前写死夸克——其他网盘必失败）
                    MultiThreadDownloadWorker.KEY_PAN to task.panKey,
                    // v7.5.0：fid 用于直链过期后回原网盘重解析
                    MultiThreadDownloadWorker.KEY_FID to task.fid,
                    MultiThreadDownloadWorker.KEY_THREADS to parseThreads(task.threadsChoice),
                    // v0.15：渐进加速 / 突破限速保护（全局偏好，对所有入口生效）
                    MultiThreadDownloadWorker.KEY_RAMP to prefs.rampMode,
                    MultiThreadDownloadWorker.KEY_IGNORE_CAP to prefs.ignoreCap,
                    // v7.8.0：稳定任务 id——分片目录按它命名，重试才能
                    // 接上同一批 part（旧实现用 work id，重试=新目录=重下）
                    MultiThreadDownloadWorker.KEY_TASK_ID to task.id,
                    MockDownloadWorker.KEY_FILE_NAME to task.fileName,
                    MockDownloadWorker.KEY_MIME to task.mimeType,
                    // v8.2.0：整夹下载相对路径（落盘建子目录用）
                    MultiThreadDownloadWorker.KEY_RELATIVE_PATH to task.relativePath,
                )
            )
            // v8.3.0：任务级自动重试的退避（Worker 在瞬时失败时返回
            // Result.retry()）——指数退避 10s/20s/40s，避免失败风暴。
            .setBackoffCriteria(
                BackoffPolicy.EXPONENTIAL,
                BACKOFF_SECONDS,
                TimeUnit.SECONDS,
            )
            .addTag(TAG)
            // v7.8.0：把稳定任务 id 打进 tag——WorkInfo 能读到 tags，
            // 但读不到 inputData。有了它，任务还在排队（还没上报进度）
            // 时也能还原真实身份，进而查到参数、接上旧分片。
            .addTag(taskTag(task.id))
            .build()

    private val recordedIds = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    override fun observeAll(): Flow<List<DownloadTask>> =
        workManager.getWorkInfosByTagFlow(TAG)
            .map { infos ->
                infos.map(::toTask)
                    .sortedByDescending { it.id }
                    .also { tasks -> tasks.forEach(::recordHistoryIfNeeded) }
            }

    /** 终态落史（v5.0.0：v3.2.8 add_history 语义——完成/失败/取消各一条，幂等）。 */
    private fun recordHistoryIfNeeded(task: DownloadTask) {
        val terminal = task.status == DownloadStatus.SUCCEEDED
                || task.status == DownloadStatus.FAILED
                || task.status == DownloadStatus.CANCELLED
        if (!terminal || !recordedIds.add(task.id)) return
        history.add(
            org.panboost.core.domain.DownloadHistoryEntry(
                ts = System.currentTimeMillis(),
                url = task.url,
                name = task.fileName,
                size = task.totalBytes,
                status = when (task.status) {
                    DownloadStatus.SUCCEEDED -> "完成"
                    DownloadStatus.FAILED -> "失败"
                    else -> "已取消"
                },
                speed = lastSpeeds.remove(task.id) ?: 0L,
            )
        )
        appLog.info(
            "history",
            "${task.fileName.take(40)} → ${when (task.status) {
                DownloadStatus.SUCCEEDED -> "完成"
                DownloadStatus.FAILED -> "失败"
                else -> "取消"
            }}"
        )
    }

    private val lastSpeeds = java.util.concurrent.ConcurrentHashMap<String, Long>()

    override fun cancel(taskId: String) {
        workManager.cancelUniqueWork(uniqueName(taskId))
    }

    override fun retry(task: DownloadTask) {
        // v5.3.3：重试重建原任务（此前误用 MockDownloadWorker——
        // "点击重试后自动变成模拟下载"的根因）
        // v7.5.0：参数先落库，保证下次 toTask 仍能还原真实 URL/fid
        val effective = applyPrefs(task)
        params.put(effective.id, effective.toParams())
        val request = if (effective.url.startsWith("mock://")) {
            mockRequest(effective)
        } else {
            urlRequest(effective)
        }
        workManager.enqueueUniqueWork(
            uniqueName(effective.id),
            ExistingWorkPolicy.REPLACE,
            request,
        )
    }

    private fun toTask(info: WorkInfo): DownloadTask {
        val workId = info.id.toString()
        // v7.8.0：**稳定任务 id**。旧实现直接拿 work id 当任务 id，
        // 而 work id 每次重试都会变，于是：
        //   ① 参数库按 task.id 存、按 workId 取 —— 永远查不到，
        //      重试时 URL 退化成 mock://，又变回"模拟下载"；
        //   ② 分片目录按 workId 命名 —— 重试必换目录，进度全废。
        // tag 在入队瞬间就有，比"等 worker 上报进度"可靠。
        val id = info.tags.firstOrNull { it.startsWith(TASK_TAG_PREFIX) }
            ?.removePrefix(TASK_TAG_PREFIX)
            ?.takeIf { it.isNotBlank() }
            ?: info.outputData.getString(MultiThreadDownloadWorker.KEY_TASK_ID)
            ?: info.progress.getString(MultiThreadDownloadWorker.KEY_TASK_ID)
            ?: workId
        // 从参数库还原真实上下文（WorkInfo 不含 inputData）
        val p = params.get(id) ?: params.get(workId)
        val fileName = info.outputData.getString(MockDownloadWorker.KEY_FILE_NAME)
            ?: info.progress.getString(MockDownloadWorker.KEY_FILE_NAME)
            ?: p?.fileName?.takeIf { it.isNotBlank() }
            ?: "panboost.bin"
        val total = maxOf(
            info.outputData.getLong(MockDownloadWorker.KEY_TOTAL, 0L),
            info.progress.getLong(MockDownloadWorker.KEY_TOTAL, 0L),
        ).let { if (it > 0) it else MockDownloadWorker.DEFAULT_TOTAL }
        val bytes = info.progress.getLong(MockDownloadWorker.KEY_BYTES, 0L)
        val speed = info.progress.getLong(
            MultiThreadDownloadWorker.KEY_SPEED, 0L
        )
        if (speed > 0) lastSpeeds[id] = speed
        val status = when (info.state) {
            WorkInfo.State.ENQUEUED -> DownloadStatus.QUEUED
            WorkInfo.State.RUNNING -> DownloadStatus.RUNNING
            WorkInfo.State.SUCCEEDED -> DownloadStatus.SUCCEEDED
            WorkInfo.State.FAILED -> DownloadStatus.FAILED
            WorkInfo.State.CANCELLED -> DownloadStatus.CANCELLED
            WorkInfo.State.BLOCKED -> DownloadStatus.QUEUED
        }
        return DownloadTask(
            id = id,
            // v7.5.0：真实 URL 优先（旧实现恒填 mock://，重试即退化为模拟下载）
            url = p?.url?.takeIf { it.isNotBlank() } ?: "mock://$fileName",
            fileName = fileName,
            mimeType = p?.mime ?: "application/octet-stream",
            totalBytes = total,
            downloadedBytes = if (status == DownloadStatus.SUCCEEDED) total else bytes,
            status = status,
            progress = if (total > 0) bytes.toFloat() / total else 0f,
            speedBps = speed,
            threadsChoice = p?.threads ?: "512",
            panKey = p?.panKey.orEmpty(),
            extraUrls = p?.extraUrls.orEmpty(),
            fid = p?.fid.orEmpty(),
            relativePath = p?.relativePath.orEmpty(),
        )
    }

    /** DownloadTask → 参数库记录（v7.5.0）。 */
    private fun DownloadTask.toParams() = DownloadTaskParamsStore.Params(
        url = url,
        extraUrls = extraUrls,
        fid = fid,
        panKey = panKey,
        threads = threadsChoice,
        fileName = fileName,
        mime = mimeType,
        relativePath = relativePath,
    )

    private fun uniqueName(id: String) = "download-$id"

    /** v7.8.0：任务 id 的 tag 前缀（WorkInfo.tags 可读，inputData 不可读）。 */
    private fun taskTag(id: String) = "$TASK_TAG_PREFIX$id"

    /** 线程选择解析（v5.1.0："auto"→0 哨兵；数字 clamp [1,1024]）。 */
    private fun parseThreads(choice: String): Int = when {
        choice.equals("auto", ignoreCase = true) ->
            MultiThreadDownloadWorker.AUTO_THREADS
        else -> (choice.toIntOrNull() ?: MultiThreadDownloadWorker.DEFAULT_THREADS)
            .coerceIn(1, MultiThreadDownloadWorker.MAX_THREADS)
    }

    companion object {
        private const val TAG = "panboost-download"

        /** v7.8.0：任务 id 的 tag 前缀。 */
        private const val TASK_TAG_PREFIX = "task:"

        private const val BACKOFF_SECONDS = 10L
    }
}
