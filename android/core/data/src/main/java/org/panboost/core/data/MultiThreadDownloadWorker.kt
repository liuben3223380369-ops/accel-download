package org.panboost.core.data

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.OkHttpClient
import okhttp3.Request
import org.panboost.core.domain.AdaptiveClimber
import org.panboost.core.domain.ChunkPreemptor
import org.panboost.core.domain.DownloadGuard
import org.panboost.core.domain.FolderCrawler
import org.panboost.core.domain.InflightSample
import org.panboost.core.domain.NodeScalingPolicy
import org.panboost.core.domain.PanBudget
import org.panboost.core.domain.PartDigests
import org.panboost.core.domain.RetryAfter
import org.panboost.core.domain.SlowLinkJudge
import org.panboost.core.domain.TransferRateMeter
import org.panboost.core.logging.AppLog
import org.panboost.core.network.QuarkApi
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * 多线程分块下载 Worker（v7.5.0：引擎健壮性版本）。
 *
 * 引擎规格（对齐 panboost.py MultiThreadDownloader 并逐项补强）：
 * - **线程 512 默认 / 1024 上限**（BLOCKS_PER_WORKER=8：任务分成
 *   threads×8 块，块大小 clamp [4MB, 64MB]——v0.14 块下限从 512KB
 *   提到 4MB，请求数降 8 倍，单连接有足够时间吃满稳态吞吐）
 * - **auto 线程**：三档分档 + >64MB 阶梯探针（1/8/64/512 找吞吐拐点）
 * - **断点续传**：块粒度 part 文件 + **块内续传**（v7.5.0：重试
 *   从块内已下字节继续，不再整块重拉）
 * - **脏响应防护**（v7.5.0）：DownloadGuard 判定 206/Content-Range/
 *   挑战页——宁可不写，也绝不把 HTML 挑战页或错位区间写进文件
 * - **直链过期自动刷新**（v7.5.0）：403/410 时回原网盘重新解析直链
 *   并原地续传（夸克直链带 e= 过期参数，大文件必踩）
 * - **百度官方链 UA**（v0.13）：下载块 UA="pan.baidu.com" 无 Referer
 *   （OpenList linkOfficial 规格——dlink 按此 UA 放行正常速度通道，
 *   浏览器 UA 被按"网页预览"降速）
 * - **421 判直链过期**（v0.13）：夸克系 CDN 对 __puus 已轮换的
 *   旧直链返回 421，自动刷新直链原地续传
 * - **全局错误预算 + 僵尸连接看门狗**（v7.5.0）：连续失败进入全局
 *   冷却；45s 无字节进展判定连接已死，击杀后块内续接
 * - 前台服务 dataSync（Android 14+ 长时下载规范）
 */
@HiltWorker
class MultiThreadDownloadWorker @AssistedInject constructor(
    @Assisted private val appContext: Context,
    @Assisted params: WorkerParameters,
    private val writer: MediaStoreDownloadsWriter,
    private val appLog: AppLog,
    private val accounts: org.panboost.core.domain.AccountRepository,
    private val driveRepos: org.panboost.core.domain.DriveRepositoryProvider,
    private val cookieProvider: LiveCookieProvider,
    private val concurrencyMemory: ConcurrencyMemory,
) : CoroutineWorker(appContext, params) {

    override suspend fun getForegroundInfo(): ForegroundInfo =
        createForegroundInfo(0, 0)

    /**
     * v7.8.0：稳定任务 id。
     *
     * 分片目录名 + 续传凭据都用它，**不能用 WorkManager 的 work id**：
     * 用户点"重试"会新建一个 OneTimeWorkRequest（新 work id），
     * 旧实现按 work id 命名目录 → 每次重试都是新目录 → 上次下到
     * 90% 的分片全部作废，从 0 开始。这是"重试等于重下"的根因。
     */
    private var taskId: String = ""

    /** v8.2.0：整夹下载相对路径（含子目录），单文件为空。落盘时据此建子目录。 */
    private var relativePath: String = ""

    /** v8.3.0：分片内容自校验——下载时记摘要、装配时比对（反磁盘损坏/块错位）。 */
    private val partDigests = PartDigests()

    // v0.9：慢链相对判据的样本池——近期完成块 (链序号, B/s)，
    // 按链排除后取中位数作基准（自校准，替代静态带宽预算）
    private val recentBps = java.util.ArrayDeque<Pair<Int, Long>>()

    /**
     * v7.8.0：Range 降级闸门。
     *
     * 探测阶段说支持 Range，不代表下载阶段一直支持——CDN 在并发
     * 上来之后把 Range 请求降级成 200 全量是真实行为（YunX 实测：
     * 迅雷类 CDN 超过 8 并发即降级）。旧实现逐块重试 4 次后抛异常，
     * 整任务失败；正确做法是承认"这条链不能分块"，整任务改单流。
     */
    private val rangeUnsupported = java.util.concurrent.atomic.AtomicBoolean(false)

    /** 运行中累计命中 RANGE_IGNORED 的块数（跨 worker 共享）。 */
    private val rangeIgnoredHits = java.util.concurrent.atomic.AtomicInteger(0)

    /**
     * 任务级进度闸门（v0.14）。
     *
     * 进度 IPC 上报与日志写必须是**任务级**节流：旧实现节流变量是
     * worker 局部量，512 个 worker 各自每 400ms 上报一次 = 每秒
     * 上千次 WorkManager IPC + 每秒上百条重复日志（真机日志一秒
     * 200 条「进度 54%」实锤）。IPC 风暴挤占 CPU/主线程，是
     * 高并发下载被拖慢的隐形元凶之一。
     */
    private val progressGate = ProgressGate()

    /** 全局进度闸门：所有 worker 共享，保证任一时刻全局至多一次放行。 */
    private class ProgressGate {
        private val lock = Any()
        private var lastReport = 0L
        private var lastLog = 0L

        fun mayReport(now: Long): Boolean = synchronized(lock) {
            if (now - lastReport >= REPORT_INTERVAL_MS) {
                lastReport = now
                true
            } else {
                false
            }
        }

        fun mayLog(now: Long): Boolean = synchronized(lock) {
            if (now - lastLog >= PROGRESS_LOG_MS) {
                lastLog = now
                true
            } else {
                false
            }
        }
    }

    /** 失败结果带 fileName（v5.3.2：历史记录不再回退 panboost.bin）。 */
    private fun fail(fileName: String): Result = Result.failure(
        androidx.work.workDataOf(
            MockDownloadWorker.KEY_FILE_NAME to fileName,
            // v7.8.0：任务 id 必须随失败结果带出——toTask() 靠它把
            // "重试"接回同一批分片（缺了它就是"重试 = 从 0 重下"）
            KEY_TASK_ID to taskId,
        )
    )

    override suspend fun doWork(): Result {
        val url = inputData.getString(KEY_URL) ?: return Result.failure()
        // v7.8.0：任务 id 由 DownloadRepositoryImpl 显式传入；
        // 缺省回退 work id（老版本排队的任务仍能跑，只是不能跨重试续传）
        taskId = inputData.getString(KEY_TASK_ID)?.takeIf { it.isNotBlank() }
            ?: id.toString()
        // v8.2.0：整夹下载相对路径（文件路径含子目录，单文件为空）
        relativePath = inputData.getString(KEY_RELATIVE_PATH).orEmpty()
        pruneStalePartDirs(taskId)
        // v6.3.0：多直链并发（aria2 multi-URI 同款）——夸克 download API
        // 每次调用返回不同 CDN 节点直链，单链独立限速；N 条直链块轮询
        // 分布，总吞吐 = N × 单链速度
        val extraUrls = inputData.getStringArray(KEY_URLS).orEmpty()
        val initialUrls = (listOf(url) + extraUrls).distinct()
        if (initialUrls.size > 1) {
            appLog.info("download", "多直链模式：${initialUrls.size} 条直链并发")
        }
        val fileName = inputData.getString(MockDownloadWorker.KEY_FILE_NAME)
            ?: "panboost.bin"
        val mime = inputData.getString(MockDownloadWorker.KEY_MIME)
            ?: "application/octet-stream"
        val threadsChoice = inputData.getInt(KEY_THREADS, DEFAULT_THREADS)
        // v6.2.0：网盘无关的下载上下文（根治三处写死夸克）——
        // panKey 经 DownloadTask 传入；URL 兜底反查（直链/历史重跑）
        val pan = panFor(inputData.getString(KEY_PAN), url)
        // v7.5.0：fid 用于直链过期后回原网盘重解析（无 fid 则只能退避重试）
        val fid = inputData.getString(KEY_FID).orEmpty()
        // v0.11：Referer/UA 与直链解析阶段必须自洽（OpenList 各驱动
        // Link 头规格实证）：
        // - 夸克/UC：UA=官方客户端 UA，Referer=网盘主页
        // - 蓝奏：OpenList Link 只带解析时同一 UA、不带 Referer
        // - 百度：v0.13 对齐 OpenList baidu_netdisk linkOfficial 规格
        //   ——UA="pan.baidu.com" 且无 Referer。这是百度的**官方客户端
        //   语义**：dlink 只认这个 UA 走正常速度通道；浏览器 UA + 浏览器
        //   Referer 会被按"网页预览"降速（单流几十 KB/s 的根因）。
        // - 其余：Referer 用 homeUrl（网盘主页域）——loginUrl 作
        //   Referer 是矛盾特征（百度 loginUrl 是 passport 登录页）
        val referer = when (pan?.key) {
            "lanzou", "baidu" -> ""
            null -> inputData.getString(KEY_REFERER) ?: ""
            else -> pan.homeUrl
        }
        // Cookie：该网盘全部域 + 登录页 host 的 WebView 实时罐合并
        // v7.6.0：不再是一次性快照——见 LiveCookieProvider 文档
        val cookieOf: () -> String = { cookieProvider.cookieFor(pan) }
        val dlCookie = cookieOf()
        // UA：夸克/UC 系（clouddrive API 家族）用官方客户端 UA，
        // 其余网盘用移动端 UA
        // v7.6.0：从桌面 Chrome UA 改移动端——UA 必须与 TLS 指纹自洽，
        // 旧组合（桌面 UA + sec-ch-ua-platform:"Windows" + OkHttp 的
        // BoringSSL 指纹 + 移动网络出口）本身就是一个矛盾特征
        val dlUa = when (pan?.key) {
            "quark" -> QuarkApi.CLIENT_UA
            "uc" -> org.panboost.core.network.UcApi.CLIENT_UA
            // 蓝奏：直链请求复用解析页同一 UA（OpenList Link 规格）
            "lanzou" -> org.panboost.core.network.LanzouDriveRepository.UA
            // 百度：v0.13 官方客户端 UA（OpenList linkOfficial 规格）
            // ——dlink 按此 UA 放行正常速度，浏览器 UA 被降速
            "baidu" -> BAIDU_DL_UA
            else -> MOBILE_UA
        }
        appLog.info(
            "download",
            "上下文：${pan?.key ?: "直链（无网盘）"} cookie=${dlCookie.length}字" +
                if (fid.isNotBlank()) " fid=${fid.take(12)}" else "",
        )

        setForeground(createForegroundInfo(0, 0))
        appLog.info("download", "开始：${fileName.take(40)}（${threadsChoice} 线程）")
        // v5.3.2：进度首报带 fileName（历史/下载屏实时拿名，不再默认名）
        setProgress(
            androidx.work.workDataOf(
                MockDownloadWorker.KEY_FILE_NAME to fileName,
                MockDownloadWorker.KEY_TOTAL to 0L,
            )
        )

        val speedTracker = SpeedTracker()
        val budget = ErrorBudget()
        val linkPool = LinkPool(
            initialUrls, fid, pan?.key.orEmpty(), driveRepos, appLog,
            invalidateCookie = { cookieProvider.invalidate() },
        )

        // v5.1.0：1024 并发前置（Dispatcher/连接池）
        // v7.6.0：**强制 HTTP/1.1** —— 本版最大的提速项。
        // 沙箱实测（8 并发 × 4MB Range，Hetzner 源，两轮独立复现）：
        //   HTTP/1.1 多连接   10.79 / 8.71 MB/s
        //   HTTP/2 单连接复用  5.28 / 5.24 MB/s
        // 原因：h2 把 N 条 Range 流压进**一条 TCP 连接**，共享同一个
        // 拥塞窗口，任何丢包还会在 TCP 层队头阻塞全部流。分块下载要的
        // 是"每条流独立拥塞窗口"，只能靠多条 TCP 连接——这也是 aria2
        // 只实现 HTTP/1.1 的原因。
        val client = OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            // v7.5.0：45s 读超时即僵尸连接看门狗——10MB 块 @ 200KB/s
            // 全程有字节流动，45s 静默必是死连接（旧 120s 让整任务
            // 卡住两分钟才恢复）
            .readTimeout(READ_TIMEOUT_S, TimeUnit.SECONDS)
            .protocols(listOf(okhttp3.Protocol.HTTP_1_1))
            // v7.6.0：256KB 接收缓冲 + TCP_NODELAY（见 TunedSocketFactory）
            .socketFactory(TunedSocketFactory())
            .dispatcher(okhttp3.Dispatcher().apply {
                maxRequests = MAX_THREADS
                maxRequestsPerHost = MAX_THREADS
            })
            .connectionPool(okhttp3.ConnectionPool(MAX_THREADS, 30, TimeUnit.SECONDS))
            .build()

        // v5.3.2：探测（HEAD 被拒 → GET Range 探测 → 全失败降级单流）
        val probe = probeRange(client, linkPool.snapshot()[0], referer, dlCookie, dlUa)
        if (probe == null) {
            appLog.warn(
                "download",
                "HEAD/Range 探测均失败（CDN 拒绝探测）——降级单流 GET：$fileName",
            )
            return downloadSingleStream(
                client, linkPool, fileName, mime, referer, cookieOf, dlUa, speedTracker,
                budget, expectsText(mime),
            )
        }
        if (!probe.rangeOk || probe.total <= 0) {
            return downloadSingleStream(
                client, linkPool, fileName, mime, referer, cookieOf, dlUa, speedTracker,
                budget, expectsText(mime),
            )
        }
        val total = probe.total

        // ---- auto 线程（v7.4.0：三档分档 + 阶梯探针） ----
        // ≤4MB→8（小文件开多了浪费）；≤64MB→32（经验中档）；
        // >64MB→阶梯探针（1/8/64/512 找吞吐拐点，在线自适应）
        val requestedThreads = if (threadsChoice == AUTO_THREADS) {
            when {
                total <= AUTO_SMALL_FILE_BYTES -> AUTO_TINY_THREADS
                total <= AUTO_TUNE_MIN_BYTES -> AUTO_MID_THREADS
                else -> {
                    // v7.5.0：探针必须带 Cookie——旧实现漏传，需登录的
                    // 直链探针全 0 字节 → auto 永远退回默认档
                    val tuned = autoTune(client, linkPool.snapshot()[0], referer, dlCookie, dlUa, total)
                    appLog.info("download", "auto 实测选定线程数: $tuned")
                    tuned
                }
            }
        } else {
            threadsChoice.coerceIn(1, MAX_THREADS)
        }

        // v0.16：并发上限 = 用户选择/auto 探针值。不再硬夹——
        // PanBudget 静态表降级为"起步参考"（见下），真正的天花板由爬山算法
        // 用实测吞吐现场探测，因此同一个网盘不同网络环境能跑出不同最优值。
        val ceilingThreads = requestedThreads.coerceIn(1, MAX_THREADS)

        // ---- 块模型（v0.17：照云析 chunkCountFor——256KB 下限 + 任务池盈余） ----
        // v0.16 用 4MB 下限把 534MB 只切成 513 块、每块 1MB：单连接 7KB/s
        // 时一块要跑 150 秒，抢占看门狗在长连接上反复掐断 → 净速归零。
        // 云析实证：块下限 256KB（MIN_CHUNK_BYTES），且块数 = threads×8
        // 的"任务池盈余"——单块 256KB 在 40KB/s 下约 6 秒完成，慢块由其他
        // worker 继续领新片覆盖，不靠掐断重连去救。
        // 块数下限也随文件大小分档（云析 bySize）：小文件不切碎。
        val minChunkBytes = 256L * 1024
        val bySizeNblocks = when {
            total < 5L * 1024 * 1024 -> 1
            total < 50L * 1024 * 1024 -> 8
            total < 500L * 1024 * 1024 -> 32
            else -> 64
        }
        // want = max(分档基数, 线程数×盈余)，再被"总大小/256KB"与 4096 封顶
        //
        // v0.18：块数上限 512 → 4096。这不是随便放宽的——**块数必须 ≥ 并发
        // 上限**，否则 `workers = min(并发, 块数)` 会把高并发卡死在块数上
        // （选 1024 实际只开 512，与 v0.15 修过、v0.14 又引入的是同一个
        // 病）。云析的"任务池盈余"是 threads×8，512 线程需要 4096 块才
        // 铺得开。块变小（256KB）单块完成更快，慢片由盈余覆盖。
        val wanted = maxOf(bySizeNblocks, ceilingThreads * BLOCKS_PER_WORKER)
        val nblocks = minOf(
            wanted,
            (total / minChunkBytes).toInt().coerceAtLeast(1),
            MAX_CHUNKS,
        ).coerceAtLeast(1)
        val block = (total + nblocks - 1) / nblocks
        // worker 数量按上限开满；实际并发由 AdaptiveClimber.limit 门控
        val workers = ceilingThreads.coerceAtMost(nblocks)
        val ceiling = workers.coerceAtLeast(AdaptiveClimber.MIN_LIMIT)

        // v0.17（云析实证修正）：起步必须保守，绝不再拿 PanBudget 拐点当起步值。
        // v0.16 的致命错误：PanBudget.forPan(quark)=512 → start=512 → 慢启动瞬间
        // 结束、512 路同时建连，单连接被压到 7KB/s，抢占看门狗疯狂掐断重连，
        // 65 秒只下 3%——日志实锤"越改越慢"。
        // 云析（CYQawa/YunX）真机稳定 MB 级的核心：默认 32 线程起步，单连接
        // 40~80KB/s，根本不触发抢占，靠"任务池盈余 + 尾部收缩"抗慢片，而非
        // 用抢占去救慢连接。这里照搬：起步 16（迅雷 8 避 503），按实测吞吐
        // 爬山向上探，天花板仍是用户选择值。
        val budgetCap = PanBudget.forPan(pan?.key)
        val safeStart = if (pan?.key == "xunlei") 8 else AdaptiveClimber.CRUISE_START / 2
        val startAt = minOf(safeStart, ceiling).coerceAtLeast(AdaptiveClimber.MIN_LIMIT)
        val climber = AdaptiveClimber(
            floor = AdaptiveClimber.MIN_LIMIT,
            ceiling = ceiling,
            start = startAt,
            recoverAfterMs = AdaptiveClimber.RECOVER_MS,
        )
        appLog.info(
            "download",
            "自适应调度（云析式保守起步）：${pan?.name ?: pan?.key ?: "直链"} 从 $startAt 起步，" +
                "上限 $ceiling（用户选择 $workers）——按实测吞吐爬山，撞限流退避后自动恢复" +
                if (budgetCap > 0 && budgetCap < ceiling) "；该盘拐点参考 $budgetCap" else "",
        )
        // v7.8.0：分片目录按**稳定任务 id** 命名（旧实现用 work id，
        // 重试即新 id → 新目录 → 上次进度全废）
        val dir = File(appContext.cacheDir, "parts_$taskId")
        // 内容身份：网盘 + fid + 文件名 + 总大小。刻意不含直链 URL
        // ——直链每次刷新都变，拿它当身份等于永远不能续传。
        val manifest = org.panboost.core.domain.PartsManifest(
            total = total,
            block = block,
            nblocks = nblocks,
            identity = "${pan?.key.orEmpty()}|$fid|$fileName|$total",
        )
        val previous = runCatching {
            File(dir, org.panboost.core.domain.PartsManifest.FILE_NAME)
                .takeIf { it.isFile }?.readText()
                ?.let { org.panboost.core.domain.PartsManifest.parse(it) }
        }.getOrNull()
        when (manifest.verdictOn(previous)) {
            org.panboost.core.domain.PartsManifest.Verdict.DISCARD -> {
                // 块计划变了 / 换了文件——旧分片拼起来是错位的，
                // 大小校验查不出来，只能整目录丢弃
                appLog.warn(
                    "download",
                    "旧分片与新计划不兼容（块 ${previous?.block}→$block、" +
                        "总长 ${previous?.total}→$total）——丢弃重下",
                )
                dir.deleteRecursively()
            }

            org.panboost.core.domain.PartsManifest.Verdict.RESUME -> {
                val lengths = (0 until nblocks).map { File(dir, "part$it").length() }
                val doneBlocks = manifest.completeBlocks(lengths)
                appLog.info(
                    "download",
                    "续传：已有 $doneBlocks/$nblocks 块完成" +
                        "（${manifest.estimateDoneBytes(lengths) / 1024 / 1024}MB）",
                )
            }

            org.panboost.core.domain.PartsManifest.Verdict.FRESH -> {
                // 没有控制文件却有分片残留 = 上次在写控制文件之前就挂了，
                // 或旧版本留下的目录——身份不明，不能用
                if (dir.exists()) dir.deleteRecursively()
            }
        }
        dir.mkdirs()
        runCatching {
            File(dir, org.panboost.core.domain.PartsManifest.FILE_NAME)
                .writeText(manifest.serialize())
        }

        appLog.info(
            "download",
            "$fileName：上限 $ceilingThreads 线程 / $nblocks 块（${block / 1024}KB/块）",
        )

        val cursor = AtomicInteger(0)
        val doneBytes = AtomicLong(0)
        val transferRate = TransferRateMeter()
        val textTarget = expectsText(mime)

        // v7.7.0：在飞分片登记表——慢连接抢占的判定依据
        val inflight = java.util.concurrent.ConcurrentHashMap<String, BlockSlot>()

        try {
            coroutineScope {
                // v7.7.0：慢连接看门狗。每 5s 采样各片瞬时速度，
                // 把「远低于同伴」的那几路掐断换连接。
                // 与既有 StallGuard 的分工：StallGuard 只救**完全卡死**
                // （45s 零字节），救不了**持续低速**——5KB/s 的连接每秒
                // 都有字节进来，看门狗永远不触发，10MB 的块要跑 34 分钟。
                val watchdog = launch {
                    var lastLoggedLimit = climber.limit
                    while (isActive) {
                        delay(ChunkPreemptor.TICK_MS)
                        val now = System.currentTimeMillis()
                        val samples = inflight.values.map { it.sample(now) }
                        // 使用只增不减的实际读取总量。旧逻辑只累加当前在飞块，
                        // 完成块离开 inflight 后会从总量中消失，把下一周期误算成
                        // 0 B/s，导致并发停止增长甚至错误回退。
                        val totalBps = transferRate.sample(now)
                        // 平均单连接速度按真实在飞连接数计算，而不是按并发上限。
                        val avg = totalBps / samples.size.coerceAtLeast(1)
                        // v0.18：**移除** v0.17 的"单连接效率低→降并发"闭环。
                        //
                        // 为什么删掉：多节点分摊后单连接速度天然偏低（512 连接
                        // 摊到 N 个 CDN 节点，每条只剩总带宽/N），这个信号
                        // 无法区分「节点内过度订阅」和「节点数不够」——两种情况
                        // 都表现为单连接低，但正确动作截然相反：
                        //   · 节点数不够 → 应该**加节点**（加直链），不是降并发；
                        //   · 节点内过度订阅 → 应该降并发。
                        // 一刀切降并发在多节点场景下必然压死总速（v0.17 的
                        // 「越改越慢」）。现在把判断交给吞吐爬山 onSample：
                        // 总吞吐跌才回退并发，这是与节点数无关的纯信号。
                        // v0.16：把实测总吞吐喂给自适应调度器——这是爬山的核心反馈。
                        // 收尾阶段在飞块变少会拉低总吞吐，AdaptiveClimber 内部按
                        // inflight 数识别并跳过，不会误判为并发过高。
                        climber.onSample(now, totalBps, samples.size)
                        val limitNow = climber.limit
                        if (limitNow != lastLoggedLimit) {
                            appLog.info(
                                "download",
                                "并发调整：$lastLoggedLimit → $limitNow（在飞 ${samples.size} 路）",
                            )
                            lastLoggedLimit = limitNow
                        }
                        for (key in ChunkPreemptor.select(samples, avg, now)) {
                            val slot = inflight[key] ?: continue
                            slot.markPreempt()
                            appLog.warn("download", "慢连接抢占：${slot.describe(now)}——掐断换连接续传")
                        }
                    }
                }
                // v0.18：**节点扩容协程**——把并行度的真正瓶颈打开。
                //
                // 背景：总吞吐 ≈ 节点数 × 单节点吞吐。真机日志里 512 并发
                // 只有 4 条直链 = 4 个 CDN 节点，每节点 128 路过度订阅，
                // 单连接被压到 7~10KB/s、总速卡在 1.1MB/s。瓶颈是**节点数**
                // 而不是连接数——加连接只是在同一个节点内互相抢带宽。
                //
                // 这里按目标节点数（并发上限 ÷ 32 路/节点）持续补链：每次
                // 扩链都要调一次 download API（拿新 CDN 节点），所以节奏
                // 由 NodeScalingPolicy 控（≥5s 间隔、每批 ≤4 条），避免
                // 对同一账号的 API 连发撞风控。
                //
                // 扩链是**追加**不是替换——旧链继续下载不受影响，慢链黑名单
                // 的索引语义也不变（若整体替换会把新链误杀，多链退化回单链）。
                val expander = launch {
                    // 不支持多节点的网盘（百度/阿里/蓝奏等 getDownloadUrls
                    // 只返回 1 条）直接不启动——省掉无谓的 API 调用。
                    if (!NodeScalingPolicy.supportsMultiNode(pan?.key)) return@launch
                    val targetNodes = NodeScalingPolicy.targetNodes(ceilingThreads)
                    while (isActive && !isStopped) {
                        val now = System.currentTimeMillis()
                        val plan = NodeScalingPolicy.planExpansion(
                            currentNodes = linkPool.nodeCount(),
                            targetNodes = targetNodes,
                            lastExpandAt = linkPool.lastExpandAt(),
                            nowMs = now,
                            expandable = true,
                        )
                        if (plan > 0) {
                            val added = linkPool.expand(plan)
                            if (added == 0) {
                                // 该文件/网盘给不出新节点——再试也是白调 API，
                                // 直接收手（worker 继续用现有节点跑完）
                                appLog.info(
                                    "download",
                                    "节点扩容：无法获得更多 CDN 节点——保持 ${linkPool.nodeCount()} 节点继续",
                                )
                                return@launch
                            }
                            appLog.info(
                                "download",
                                "节点扩容：现 ${linkPool.nodeCount()} 个 CDN 节点" +
                                    "（目标 $targetNodes），当前每节点约 " +
                                    "${NodeScalingPolicy.connectionsPerNode(climber.limit, linkPool.nodeCount())} " +
                                    "路连接（上限 $ceilingThreads）",
                            )
                        }
                        delay(NodeScalingPolicy.EXPAND_INTERVAL_MS)
                    }
                }
                (0 until workers).map { rank ->
                    async(Dispatchers.IO) {
                        // v7.7.0：错峰建连。512 路同时握手 = 瞬间 512 次
                        // TCP+TLS，路由器/网卡在这里排队，体感是"一开始卡住、
                        // 速度曲线一蹦一蹦"；同时也是一个很好认的自动化特征。
                        if (rank > 0) delay(minOf(rank, STAGGER_CAP) * STAGGER_MS)
                        downloadLoop(
                            client, linkPool, referer, cookieOf, dlUa, workers, total, block,
                            nblocks, dir, cursor, doneBytes, speedTracker, transferRate, climber,
                            budget, rank, textTarget, inflight, pan?.key.orEmpty(),
                            gate = progressGate,
                        )
                    }
                }.awaitAll()
                watchdog.cancel()
                expander.cancel()
            }
            if (isStopped) {
                dir.deleteRecursively()
                return fail(fileName)
            }

            reportProgress(doneBytes.get(), total, speedTracker.rate())
            appLog.info(
                "download",
                "全块完成：$nblocks 块 / ${climber.describe()}",
            )

            // ---- v7.9.0：顺序落盘装配（免合并 + 提交偏移崩溃恢复） ----
            // 校验所有分片完整才进入装配阶段（缺块在下载阶段就该发现）
            val missing = (0 until nblocks).count { i ->
                File(dir, "part$i").length() != blockSizeOf(i, block, total)
            }
            if (missing > 0) {
                appLog.error("download", "装配前校验失败：$missing/$nblocks 块不完整")
                dir.deleteRecursively()
                return fail(fileName)
            }
            assembleSequential(
                dir = dir,
                fileName = fileName,
                mime = mime,
                total = total,
                block = block,
                nblocks = nblocks,
                appLog = appLog,
            )
            dir.deleteRecursively()
            appLog.info(
                "download",
                "完成：$fileName（${fmt(speedTracker.rate())}/s，${climber.limit} 并发 / 上限 $ceilingThreads）",
            )
            // v7.6.0：记住该网盘"已验证安全"的并发上界——下次任务
            // 直接从这儿起步，不必重新撞一遍 CDN 的并发墙
            concurrencyMemory.record(
                pan?.key.orEmpty(), climber.limit, climber.throttledCount > 0,
            )
            // v7.3.0：完成通知（点击跳 App）
            notifyDone(fileName, total)
            return Result.success(
                androidx.work.workDataOf(
                    MockDownloadWorker.KEY_BYTES to total,
                    MockDownloadWorker.KEY_TOTAL to total,
                    KEY_SPEED to speedTracker.rate(),
                )
            )
        } catch (e: RangeUnsupportedException) {
            // v7.8.0：服务端在下载途中把 Range 降级成 200 全量。
            //
            // 探测阶段过了不代表下载阶段一直支持——CDN 在并发上来后
            // 降级 Range 是真实行为（YunX 实测迅雷类 CDN 超 8 并发即
            // 降级）。旧实现让每块重试 4 次再抛，整任务失败；实际
            // 只需要**换模型**：丢掉分片，从 0 单流拉一遍。
            appLog.warn(
                "download",
                "该直链不支持分块（Range 被忽略）→ 整任务降级单流：$fileName",
            )
            dir.deleteRecursively()
            return downloadSingleStream(
                client, linkPool, fileName, mime, referer, cookieOf, dlUa, speedTracker,
                budget, textTarget,
            )
        } catch (e: Exception) {
            if (isStopped) dir.deleteRecursively()
            // v7.6.0：只有"撞过限流"的失败才下调记忆值——磁盘满/取消
            // 这类失败与并发无关，不能污染学习结果
            if (climber.throttledCount > 0) {
                concurrencyMemory.record(pan?.key.orEmpty(), climber.limit, throttled = true)
            }
            appLog.error("download", "失败：$fileName——${e.message?.take(80)}")
            // v8.3.0：任务级自动重试（对齐 aria2/N_m3u8DL-RE/ABDM/云析——
            // 主流下载器都有，本项目此前只有块级重试、块耗尽即整任务失败）。
            // 分片留在 dir 里不删，重跑时块内续传接着来；用户取消(isStopped)
            // 不重试，避免"取消后又自己跑起来"。次数由 WorkManager 的
            // runAttemptCount 约束，backoff 在 DownloadRepositoryImpl 配置。
            if (!isStopped && runAttemptCount < MAX_TASK_RETRIES) {
                appLog.warn(
                    "download",
                    "任务级重试 ${runAttemptCount + 1}/$MAX_TASK_RETRIES：$fileName" +
                        "（分片保留，重跑续传）",
                )
                return Result.retry()
            }
            dir.deleteRecursively()
            return fail(fileName)
        }
    }

    /**
     * v7.8.0：清理长期没动过的分片目录。
     *
     * 分片现在能跨重试续传（这是好事），代价是"失败后再也没人点的
     * 任务"会在 cacheDir 里留下几十上百 MB 的 part。Android 的
     * cacheDir 由系统按需清理，但系统只看总量、不看价值——真到要清
     * 的时候往往连正在用的目录一起删。这里主动回收 7 天没写过的。
     */
    private fun pruneStalePartDirs(currentTaskId: String) {
        runCatching {
            val now = System.currentTimeMillis()
            appContext.cacheDir.listFiles()?.forEach { f ->
                if (!f.isDirectory) return@forEach
                if (!f.name.startsWith("parts_")) return@forEach
                if (f.name == "parts_$currentTaskId") return@forEach
                if (now - f.lastModified() > STALE_PARTS_MS) {
                    if (f.deleteRecursively()) {
                        appLog.info("download", "清理过期分片目录：${f.name}")
                    }
                }
            }
        }
    }

    /** 第 i 块应有的字节数（末块可能短）。 */
    private fun blockSizeOf(i: Int, block: Long, total: Long): Long {
        val start = i.toLong() * block
        return (minOf(start + block, total) - start).coerceAtLeast(0)
    }

    /**
     * v7.9.0：顺序落盘装配。
     *
     * 优先用可 seek 的 MediaStore fd 把每个 part 按 offset 直接写进最终文件，
     * 每块 fsync 成功后才持久化提交偏移——崩溃后重跑只认 committed 前缀，
     * 跳过已提交块，不必整份重下。边写边删 part，峰值磁盘约 1×。
     *
     * 个别 ROM 拒绝 "rw" fd 时（openSeekable 返回 null），回退到 v7.7.0 的
     * 流式合并——功能不退化，只是失去崩溃恢复粒度。
     */
    private fun assembleSequential(
        dir: File,
        fileName: String,
        mime: String,
        total: Long,
        block: Long,
        nblocks: Int,
        appLog: AppLog,
    ) {
        val assembler = SequentialAssembler(dir, total)
        val state = assembler.current()
        val subDir = FolderCrawler.dirPart(relativePath)
        val seekable = writer.openSeekable(fileName, mime, state.uri, subDir)

        if (seekable == null) {
            // ---- 回退：v7.7.0 流式合并（兼容拒绝 rw 的平台） ----
            appLog.info("download", "顺序落盘不可用，回退流式合并：$fileName")
            val output = writer.create(fileName, mime, subDir)
            try {
                var merged = 0L
                val buf = ByteArray(COPY_BUF)
                for (i in 0 until nblocks) {
                    val part = File(dir, "part$i")
                    // v8.3.0：流式合并也做分片内容校验（与顺序落盘路径一致）
                    val verifyDigest = if (partDigests.has(i)) partDigests.newAccumulator() else null
                    part.inputStream().use { input ->
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            output.stream.write(buf, 0, n)
                            verifyDigest?.update(buf, 0, n)
                            merged += n
                        }
                    }
                    if (verifyDigest != null && !partDigests.matches(i, verifyDigest)) {
                        throw IOException("块#$i 内容校验失败：下载后内容被改动（拒绝保存损坏文件）")
                    }
                    part.delete()
                }
                check(merged == total) { "合并大小不符：$merged / $total" }
                output.finish()
            } catch (e: Exception) {
                output.abort()
                throw e
            }
            return
        }

        // ---- 顺序落盘：按 offset 写入 + 提交偏移 ----
        val buf = ByteArray(COPY_BUF)
        var commit = state.commit
        try {
            val resumed = commit.committed > 0
            if (resumed) {
                appLog.info(
                    "download",
                    "顺序落盘续接：已提交 ${commit.committed}/$total 字节，跳过已完成块",
                )
            }
            for (i in 0 until nblocks) {
                val start = i.toLong() * block
                val end = minOf(start + block, total)
                if (assembler.isCommitted(start, end, commit)) continue
                val part = File(dir, "part$i")
                val expected = end - start
                if (!part.exists() || part.length() != expected) {
                    throw IOException("装配块#$i 缺失/长度异常：${part.length()} / $expected")
                }
                var written = 0L
                // v8.3.0：装配时重算该片摘要，与下载时记录的比对——
                // 检出磁盘写入损坏/块错位（内容级，长度校验查不出来）。
                val verifyDigest = if (partDigests.has(i)) partDigests.newAccumulator() else null
                RandomAccessFile(part, "r").use { src ->
                    src.seek(0)
                    while (true) {
                        val n = src.read(buf)
                        if (n < 0) break
                        seekable.writeAt(start + written, buf, n)
                        verifyDigest?.update(buf, 0, n)
                        written += n
                    }
                    if (written != expected) {
                        throw IOException("块#$i 装配长度异常：$written / $expected")
                    }
                }
                if (verifyDigest != null && !partDigests.matches(i, verifyDigest)) {
                    throw IOException("块#$i 内容校验失败：下载后内容被改动（拒绝保存损坏文件）")
                }
                // fsync 之后才提交偏移——保证控制块永不领先于落盘数据
                seekable.sync()
                commit = commit.commit(written)
                assembler.persist(commit, seekable.uriString)
                part.delete()
            }
            check(seekable.length() == total) {
                "装配大小不符：${seekable.length()} / $total"
            }
            seekable.finish()
            assembler.reset()
            appLog.info(
                "download",
                if (resumed) "顺序落盘完成（续接）：$fileName"
                else "顺序落盘完成：$fileName",
            )
        } catch (e: Exception) {
            seekable.abort()
            throw e
        }
    }

    /** worker 主循环：取块 → 下载（断点跳过/块内续传/退避）。 */
    private suspend fun downloadLoop(
        client: OkHttpClient,
        linkPool: LinkPool,
        referer: String,
        cookieOf: () -> String,
        dlUa: String,
        maxWorkers: Int,
        total: Long,
        block: Long,
        nblocks: Int,
        dir: File,
        cursor: AtomicInteger,
        doneBytes: AtomicLong,
        speedTracker: SpeedTracker,
        transferRate: TransferRateMeter,
        climber: AdaptiveClimber,
        budget: ErrorBudget,
        workerRank: Int,
        expectsText: Boolean,
        inflight: java.util.concurrent.ConcurrentHashMap<String, BlockSlot>,
        panKey: String = "",
        gate: ProgressGate? = null,
    ) {
        while (!isStopped) {
            // v7.8.0：一旦确认服务端忽略 Range，全部 worker 立即收工，
            // 由 doWork 改走单流——继续派块只会再撞出一堆 200
            if (rangeUnsupported.get()) return
            // v7.6.0：AIMD 门控——worker 序号 < 当前配额才干活；
            // 排队期间顺带推进慢启动时钟（时间驱动，不再依赖块完成）。
            // 排队是正常状态，不逐 worker 写日志；旧实现一次调档可刷数百条
            // INFO，日志 I/O 会反过来抢占下载线程和磁盘。
            while (!isStopped && workerRank >= climber.limit) {
                climber.onTick(System.currentTimeMillis())
                delay(50)
            }
            if (isStopped) return
            val i = cursor.getAndIncrement()
            if (i >= nblocks) return
            // v6.3.0：块轮询分布到多条直链；v6.4.0：慢链黑名单顺延
            // v7.6.0：黑名单按 LinkPool 的 epoch 分区——直链刷新后
            // 旧索引含义已变，必须整批作废（否则新链被旧记录误杀）
            val urls = linkPool.snapshot()
            val epoch = linkPool.epoch()
            var linkIdx = i % urls.size.coerceAtLeast(1)
            if (urls.size > 1 && linkPool.isSlow(epoch, linkIdx)) {
                linkIdx = (linkIdx + 1) % urls.size
                if (linkPool.isSlow(epoch, linkIdx)) {
                    linkIdx = (linkIdx + 1) % urls.size
                }
            }
            val start = i.toLong() * block
            val endExclusive = minOf(start + block, total)
            val partFile = File(dir, "part$i")
            // v7.5.0：块内续传——part 已有一部分则从断点继续；
            // 历史遗留的超长 part（旧版本写坏）直接丢弃
            if (partFile.length() > endExclusive - start) {
                partFile.delete()
            }
            if (partFile.length() == endExclusive - start) {
                doneBytes.addAndGet(endExclusive - start)
                continue
            }
            // v8.3.0：为该块准备内容摘要——把断点续传已有的前缀喂进去，
            // 之后 fetchBlock 边写边更新，块成功后 finish。装配时重算比对，
            // 检出磁盘损坏/块错位。前缀读取失败只跳过该片校验，不弄挂下载。
            val blockIndex = i
            if (partFile.length() > 0) {
                val prefix = ByteArray(64 * 1024)
                RandomAccessFile(partFile, "r").use { raf ->
                    while (true) {
                        val n = raf.read(prefix)
                        if (n <= 0) break
                        partDigests.update(blockIndex, prefix, n)
                    }
                }
            }
            val t0 = System.currentTimeMillis()
            // v7.7.0：登记在飞分片（看门狗据此判定慢连接）
            val slot = BlockSlot(i.toString(), endExclusive - start)
            slot.received.set(partFile.length())
            inflight[slot.key] = slot
            try {
                // v7.7.0：抢占是「换连接」不是「换块」——必须在**同一块**上重试。
                // 若在此处 continue，cursor 已越过该块，缺块要到合并阶段才暴露。
                var handovers = 0
                while (true) {
                    try {
                        fetchBlock(
                            client, linkPool, linkIdx, referer, cookieOf,
                            start, endExclusive, partFile, dlUa, climber, budget, expectsText, slot,
                            partDigests, i, transferRate, speedTracker,
                        )
                        break
                    } catch (e: PreemptedException) {
                        if (isStopped) return
                        // 慢连接被抢占：换连接从已收字节续传，**不算失败**——
                        // 不退避、不记错误预算、不进慢链黑名单（链本身没问题，
                        // 只是这条连接恰好落在慢节点上）
                        if (++handovers > ChunkPreemptor.MAX_PER_CHUNK) {
                            throw IOException("慢连接换连接 $handovers 次仍无改善")
                        }
                        appLog.warn(
                            "download",
                            "片#$i 换连接续传（第 $handovers 次，已收 ${partFile.length() / 1024}KB）",
                        )
                    }
                }
            } catch (e: Exception) {
                if (isStopped) return
                budget.onFailure()
                throw e
            } finally {
                inflight.remove(slot.key)
            }
            // v0.9：慢链判据改「相对自校准」——真机日志 #47 实锤静态带宽
            // 预算误杀：夸克 4 链×128 块，单块 29~49KB/s（聚合 25MB/s 超
            // 预算），四链全进黑名单后速度塌方。现在只跟**其他链近期完成
            // 块速的中位数**比（<35% 才杀），任何并发规模自动校准。
            val dt = System.currentTimeMillis() - t0
            if (dt > 0 && urls.size > 1) {
                val bps = (endExclusive - start) * 1000 / dt
                val others = synchronized(recentBps) {
                    recentBps.filter { it.first != linkIdx }.map { it.second }
                }
                if (SlowLinkJudge.isSlowRelative(bps, others)) {
                    if (linkPool.markSlow(epoch, linkIdx)) {
                        val medianKb = others.filter { it > 0 }.sorted()
                            .getOrNull(others.size / 2)?.div(1024) ?: 0
                        appLog.info(
                            "download",
                            "慢链 #$linkIdx 进黑名单（单块 ${bps / 1024}KB/s，" +
                                "其他链中位 ${medianKb}KB/s）——后续块跳过",
                        )
                    }
                }
                synchronized(recentBps) {
                    recentBps.addLast(linkIdx to bps)
                    while (recentBps.size > 48) recentBps.removeFirst()
                }
            }
            budget.onSuccess()
            doneBytes.addAndGet(partFile.length())
            // 速度已在读取循环按实际字节累计，此处不能再加整块长度。
            // v0.16：并发增长改由看门狗的吞吐反馈（AdaptiveClimber.onSample）驱动
            // v5.5.0：进度节流（setProgress 是 WorkManager IPC）
            // v0.14：节流必须**任务级全局**——旧实现 lastReport/lastLog
            // 是 worker 局部变量，512 个 worker 各自节流 = 每秒上千次
            // IPC 上报 + 日志写（日志里一秒 200 条重复「进度 54%」的
            // 根因），IPC 挤占 CPU/IO 本身就在拖慢下载
            val now = System.currentTimeMillis()
            if (gate?.mayReport(now) != false) {
                reportProgress(doneBytes.get(), total, speedTracker.rate())
            }
            // v6.2.1：周期进度日志（速度/百分比/并发）——同上一把全局闸
            if (gate?.mayLog(now) != false) {
                val done = doneBytes.get()
                val pct = if (total > 0) done * 100 / total else 0
                appLog.info(
                    "download",
                    "进度 $pct%（${done / 1024 / 1024}/${total / 1024 / 1024}MB）" +
                            " ${fmt(speedTracker.rate())}/s 并发${climber.limit}/$maxWorkers",
                )
            }
            // 块间随机抖动（防风控：避免完美等间隔请求）
            delay(JITTER_MS.random())
        }
    }

    /**
     * 单块 Range 请求（v7.5.0：守卫 + 块内续传 + 直链刷新）。
     *
     * 流程：取当前直链 → 从块内已下位置发 Range → 守卫判定 →
     * - OK：追加写入，校验块长
     * - RANGE_IGNORED / BAD_RANGE / CHALLENGE：**不写一个字节**，
     *   按不可信处理（退避/报错），避免污染 part
     * - EXPIRED：回原网盘重解析直链，原地续传（最多 2 次）
     * - RATE_LIMITED / SERVER_ERROR：指数退避 + 砍并发配额
     */
    private suspend fun fetchBlock(
        client: OkHttpClient,
        linkPool: LinkPool,
        linkIdx: Int,
        referer: String,
        cookieOf: () -> String,
        start: Long,
        endExclusive: Long,
        partFile: File,
        dlUa: String,
        climber: AdaptiveClimber? = null,
        budget: ErrorBudget,
        expectsText: Boolean,
        /** v7.7.0：在飞分片登记项（看门狗采样 + 主动掐断用）；null = 不参与抢占。 */
        slot: BlockSlot? = null,
        /** v8.3.0：分片内容自校验累加器；null = 不校验。 */
        digests: PartDigests? = null,
        /** v8.3.0：当前块序号（摘要索引）。 */
        blockIndex: Int = -1,
        /** 实际网络读取累计，供看门狗计算单调吞吐。 */
        transferRate: TransferRateMeter,
        /** 界面速度窗口，同样按实际读取更新。 */
        speedTracker: SpeedTracker,
    ) {
        val wantLen = endExclusive - start
        var attempt = 0
        var refreshes = 0
        var lastVerdict: DownloadGuard.Verdict? = null

        while (attempt < MAX_ATTEMPTS) {
            if (isStopped) throw IOException("已取消")
            budget.await()
            // 每轮开始清掉上一轮的抢占标志，否则会立刻再抛一次
            slot?.preempt?.set(false)
            val urls = linkPool.snapshot()
            if (urls.isEmpty()) throw IOException("无可用直链")
            val url = urls[linkIdx % urls.size]
            // 超长 part（上一轮服务器多吐了字节）先截断，否则 have 会被
            // 夹到 wantLen 直接误判"已完成"，把脏数据留到合并阶段
            if (partFile.length() > wantLen) partFile.delete()
            // 块内续传：从已下字节继续（part 只会在 OK 判定后追加）
            val have = partFile.length().coerceIn(0L, wantLen)
            if (have >= wantLen) return
            val from = start + have
            // v7.6.0：Cookie 每次现取——直链签名与 __puus 绑定，刷新
            // 直链后必须配刷新后的 Cookie，否则新链立即再 403
            val cookieNow = cookieOf()
            val request = Request.Builder()
                .url(url)
                .apply { if (referer.isNotBlank()) header("Referer", referer) }
                .header("User-Agent", dlUa)
                .header("Range", "bytes=$from-${endExclusive - 1}")
                .apply { if (cookieNow.isNotBlank()) header("Cookie", cookieNow) }
                .build()

            var verdict: DownloadGuard.Verdict = DownloadGuard.Verdict.SERVER_ERROR
            var written = 0L
            // v8.3.0：服务端 Retry-After 头（限流时尊重它，见 RetryAfter）
            var retryAfterHeader: String? = null
            try {
                // v7.7.0：登记 Call——抢占必须**主动 cancel**。
                // 只置标志位对"连接被 CDN 挂住、read 阻塞"的场景无效：
                // 读循环根本没机会跑到检查那一行。
                val call = client.newCall(request)
                slot?.bind(call)
                call.execute().use { resp ->
                    val ct = resp.header("Content-Type")
                    val body = resp.body
                    // 同一个 InputStream 只取一次（byteStream() 重复调用会
                    // 各自套一层缓冲，前缀字节会丢）
                    val stream = body?.byteStream()
                    // 只在可能承载挑战页时才嗅探前 512 字节（二进制 206 不嗅探）
                    val peeked: ByteArray? = if (stream != null &&
                        (DownloadGuard.isTextual(ct) || resp.code != 206)
                    ) {
                        readPrefix(stream, PEEK_BYTES)
                    } else {
                        null
                    }
                    val obs = DownloadGuard.Observation(
                        code = resp.code,
                        contentType = ct,
                        contentRange = resp.header("Content-Range"),
                        contentLength = resp.header("Content-Length")?.toLongOrNull() ?: -1L,
                        rangeStart = from,
                        rangeEndInclusive = endExclusive - 1,
                        cfMitigated = resp.header("cf-mitigated"),
                        server = resp.header("Server"),
                        bodyPrefix = peeked?.toString(Charsets.UTF_8),
                        expectsText = expectsText,
                    )
                    verdict = DownloadGuard.judge(obs)
                    if (verdict == DownloadGuard.Verdict.RATE_LIMITED ||
                        verdict == DownloadGuard.Verdict.SERVER_ERROR
                    ) {
                        retryAfterHeader = resp.header("Retry-After")
                    }

                    if (verdict == DownloadGuard.Verdict.OK) {
                        if (stream == null) throw IOException("块响应空")
                        val out = FileOutputStream(partFile, have > 0)
                        out.use { o ->
                            var totalWritten = 0L
                            // v8.3.0：硬截断——本轮最多只写"该块剩余额度"，服务端多吐的
                            // 字节直接丢弃（借鉴云析），杜绝 part 超长污染块边界。
                            val remaining = wantLen - have
                            peeked?.let {
                                val take = minOf(it.size.toLong(), remaining - totalWritten).toInt()
                                if (take > 0) {
                                    o.write(it, 0, take)
                                    digests?.update(blockIndex, it, take)
                                    transferRate.addBytes(take.toLong())
                                    speedTracker.add(take.toLong())
                                    slot?.received?.addAndGet(take.toLong())
                                    totalWritten += take
                                }
                            }
                            val input = StallGuardInputStream(stream, STALL_MS)
                            val buf = ByteArray(COPY_BUF)
                            while (true) {
                                if (isStopped) throw IOException("已取消")
                                val room = remaining - totalWritten
                                if (room <= 0) break // 已写满该块，多余响应体不再读
                                val n = input.read(buf)
                                if (n < 0) break
                                val take = minOf(n.toLong(), room).toInt()
                                o.write(buf, 0, take)
                                digests?.update(blockIndex, buf, take)
                                totalWritten += take
                                // 按每次实际读取累计，完成块从在飞表移除也不会丢统计。
                                transferRate.addBytes(take.toLong())
                                speedTracker.add(take.toLong())
                                // v7.7.0：给看门狗喂采样，并检查抢占标志。
                                // 已写字节全部保留，下一轮从 partFile.length() 续传。
                                slot?.received?.addAndGet(take.toLong())
                                if (slot?.preempt?.get() == true) throw PreemptedException()
                            }
                            written = totalWritten
                        }
                        val expectThisRun = wantLen - have
                        if (written < expectThisRun) {
                            // 短读：保留已写字节，按失败重试（块内续传接着来）
                            throw IOException("块短读：$written / $expectThisRun")
                        }
                        if (partFile.length() != wantLen) {
                            throw IOException("块长度异常：${partFile.length()} / $wantLen")
                        }
                        // v8.3.0：块内容完整，结算摘要供装配阶段比对
                        digests?.finish(blockIndex)
                        return
                    }
                }
            } catch (e: Exception) {
                if (isStopped) throw e
                // v7.7.0：抢占会 cancel 掉 Call，阻塞中的 read 立刻抛 IOException。
                // 这**不是失败**——按"换连接"上报，由调用方零退避续传。
                if (e is PreemptedException || slot?.preempt?.get() == true) {
                    throw PreemptedException()
                }
                // 网络异常：保留已写字节（块内续传），退避后重试
                lastVerdict = lastVerdict ?: DownloadGuard.Verdict.SERVER_ERROR
                attempt++
                if (attempt >= MAX_ATTEMPTS) throw e
                val wait = BACKOFF_MS[minOf(attempt - 1, BACKOFF_MS.size - 1)]
                appLog.warn(
                    "download",
                    "块重试 ${attempt}/${MAX_ATTEMPTS}（${e.message?.take(40)}）等待 ${wait}ms",
                )
                delay(wait)
                continue
            }

            // ---- 非 OK 判定：分类处置 ----
            lastVerdict = verdict
            when (verdict) {
                DownloadGuard.Verdict.EXPIRED -> {
                    // 直链过期：回原网盘重解析，然后原地续传（不计失败预算）
                    if (refreshes >= MAX_REFRESH_PER_BLOCK) {
                        throw IOException("直链过期且刷新 ${refreshes} 次仍无效")
                    }
                    refreshes++
                    val ok = linkPool.refresh()
                    appLog.warn(
                        "download",
                        if (ok) "直链过期 → 已刷新新链，块内续传（第 $refreshes 次）"
                        else "直链过期 → 刷新失败（无 fid 或网盘未接入），退避重试",
                    )
                    if (!ok) {
                        attempt++
                        delay(BACKOFF_MS[minOf(attempt, BACKOFF_MS.size - 1)])
                    }
                }

                DownloadGuard.Verdict.CHALLENGE -> {
                    // 挑战页无法在 Worker 内交互式通过：砍并发 + 退避，
                    // 并把原因写进日志（用户可在「账号」页重新登录后重跑）
                    climber?.onThrottled(System.currentTimeMillis())
                    attempt++
                    appLog.warn(
                        "download",
                        "命中验证挑战页（${DownloadGuard.describe(verdict)}）" +
                            "——${climber?.describe() ?: ""}，退避 ${CHALLENGE_BACKOFF_MS}ms；" +
                            "若持续失败请到「账号」页重新登录该网盘",
                    )
                    delay(CHALLENGE_BACKOFF_MS)
                }

                DownloadGuard.Verdict.RATE_LIMITED,
                DownloadGuard.Verdict.SERVER_ERROR -> {
                    climber?.onThrottled(System.currentTimeMillis())
                    attempt++
                    val local = BACKOFF_MS[minOf(attempt - 1, BACKOFF_MS.size - 1)]
                    // v8.3.0：尊重服务端 Retry-After（反风控）——服务端明确
                    // 要求的等待是下限，本地指数退避保底，取较大者。
                    val wait = RetryAfter.resolve(retryAfterHeader, local)
                    appLog.warn(
                        "download",
                        "${DownloadGuard.describe(verdict)}：${climber?.describe() ?: ""}，" +
                            "退避 ${wait}ms" +
                            if (retryAfterHeader != null) "（遵循 Retry-After: $retryAfterHeader）" else "",
                    )
                    delay(wait)
                }

                DownloadGuard.Verdict.RANGE_IGNORED -> {
                    // v7.8.0：**不再逐块死磕**。200 全量意味着服务端
                    // 根本没按区间返回，这个块永远拿不到——重试 4 次
                    // 只是让整任务晚 4 轮才失败。累计 2 块命中即判定
                    // 「该直链不支持分块」，置闸门让所有 worker 退出，
                    // 整任务改单流（YunX 容忍 3 次后降级，同一结论）。
                    attempt++
                    if (rangeIgnoredHits.incrementAndGet() >= RANGE_IGNORED_TOLERANCE) {
                        rangeUnsupported.set(true)
                        throw RangeUnsupportedException(
                            "服务端忽略 Range（200 全量）——分块模型不适用",
                        )
                    }
                    appLog.warn(
                        "download",
                        "${DownloadGuard.describe(verdict)}：本次响应丢弃（未写盘），换链重试",
                    )
                    linkPool.rotate(linkIdx + attempt)
                }

                DownloadGuard.Verdict.BAD_RANGE -> {
                    // 不写盘、不重试同一条链——换链或直接失败（写下去就是脏数据）
                    attempt++
                    if (attempt >= MAX_ATTEMPTS) {
                        throw IOException("${DownloadGuard.describe(verdict)}——拒绝写入脏数据")
                    }
                    appLog.warn(
                        "download",
                        "${DownloadGuard.describe(verdict)}：本次响应丢弃（未写盘），换链重试",
                    )
                    linkPool.rotate(linkIdx + attempt)
                }

                DownloadGuard.Verdict.RANGE_UNSATISFIABLE -> {
                    // v7.8.0：416 = 我们请求的区间超出服务端对象的范围。
                    // 这不是"脏数据"，而是**服务端文件比预期短**（对象被
                    // 替换 / total 来自过期元数据）。先回网盘重解析一次
                    // 拿真实长度，仍 416 就明确报长度不符，而不是含糊的
                    // "Content-Range 不符"。
                    // （okdownload 也把 416 当"特例放行"，不直接判死。）
                    val refreshed = refreshes < MAX_REFRESH_PER_BLOCK && linkPool.refresh()
                    if (refreshed) {
                        refreshes++
                        appLog.warn(
                            "download",
                            "416 区间越界——已重解析直链（第 $refreshes 次），重试",
                        )
                    } else {
                        throw IOException(
                            "服务端文件长度与预期不符（416）：请求区间 $start-${endExclusive - 1}",
                        )
                    }
                }

                else -> {
                    attempt++
                    if (attempt >= MAX_ATTEMPTS) {
                        throw IOException(DownloadGuard.describe(verdict))
                    }
                    delay(BACKOFF_MS[minOf(attempt - 1, BACKOFF_MS.size - 1)])
                }
            }
        }
        throw IOException(
            "块下载失败（最后判定：${lastVerdict?.let { DownloadGuard.describe(it) } ?: "未知"}）"
        )
    }

    /** 进度上报（字节 + 速率）。 */
    private suspend fun reportProgress(done: Long, total: Long, speed: Long) {
        setProgress(
            androidx.work.workDataOf(
                MockDownloadWorker.KEY_BYTES to done,
                MockDownloadWorker.KEY_TOTAL to total,
                KEY_SPEED to speed,
                // v7.8.0：进度里也带任务 id——toTask() 靠它还原
                // 原始任务身份（否则重试拿到的 id 是 work id）
                KEY_TASK_ID to taskId,
            )
        )
    }

    /**
     * auto 线程探针（v7.4.0：阶梯探测找吞吐拐点）。
     *
     * v3.2.8 旧探针 ratio=v16/v1 恒 ≤16（物理上限），coerceIn(16,512)
     * 永远命中下限——探针形同虚设。v7.4.0 改阶梯：测 1/8/64/512
     * 并发吞吐，找增益比 <1.5（饱和拐点）的档位。
     * v7.5.0：补传 Cookie（旧实现漏传，需登录直链探针全 0）。
     */
    private fun autoTune(
        client: OkHttpClient,
        url: String,
        referer: String,
        dlCookie: String,
        dlUa: String,
        total: Long,
    ): Int {
        return try {
            val ms = 2_000L
            val v1 = probeSpeed(client, url, referer, dlCookie, dlUa, 1, ms, total)
            val v8 = probeSpeed(client, url, referer, dlCookie, dlUa, 8, ms, total)
            val v64 = probeSpeed(client, url, referer, dlCookie, dlUa, 64, ms, total)
            val v512 = probeSpeed(client, url, referer, dlCookie, dlUa, 512, ms, total)
            appLog.info(
                "download",
                "auto 探针：v1=${v1 / 1024}KB/s v8=${v8 / 1024}KB/s " +
                    "v64=${v64 / 1024}KB/s v512=${v512 / 1024}KB/s",
            )
            if (v1 <= 0) return DEFAULT_THREADS
            val steps = listOf(8 to v8, 64 to v64, 512 to v512)
            var chosen = 8
            var prevBps = v1
            for ((n, bps) in steps) {
                if (bps <= 0) break
                val gain = bps.toDouble() / prevBps
                appLog.info("download", "auto 探针：$n 并发增益 x${"%.2f".format(gain)}")
                if (gain < AUTO_TUNE_GAIN_THRESHOLD) break
                chosen = n
                prevBps = bps
            }
            chosen.coerceIn(SMALL_FILE_THREADS, MAX_THREADS)
        } catch (_: Exception) {
            DEFAULT_THREADS
        }
    }

    /** 并发探针：n 个连接各读 ms 毫秒，返回合计 B/s。 */
    private fun probeSpeed(
        client: OkHttpClient,
        url: String,
        referer: String,
        dlCookie: String,
        dlUa: String,
        n: Int,
        ms: Long,
        total: Long,
    ): Long {
        val bytes = AtomicLong(0)
        val threads = (0 until n).map { i ->
            Thread {
                try {
                    val start = (i.toLong() * 4 * 1024 * 1024) % total
                    val request = Request.Builder()
                        .url(url)
                        .apply { if (referer.isNotBlank()) header("Referer", referer) }
                        .header("User-Agent", dlUa)
                        .header("Range", "bytes=$start-${start + 4 * 1024 * 1024 - 1}")
                        .apply { if (dlCookie.isNotBlank()) header("Cookie", dlCookie) }
                        .build()
                    client.newCall(request).execute().use { resp ->
                        if (resp.isSuccessful) {
                            val buf = ByteArray(64 * 1024)
                            resp.body?.byteStream()?.use { input ->
                                val deadline = System.currentTimeMillis() + ms
                                while (System.currentTimeMillis() < deadline) {
                                    val rd = input.read(buf)
                                    if (rd < 0) break
                                    bytes.addAndGet(rd.toLong())
                                }
                            }
                        }
                    }
                } catch (_: Exception) {
                }
            }
        }
        threads.forEach { it.start() }
        threads.forEach { it.join(ms + 3_000) }
        return bytes.get() * 1000 / ms
    }

    /**
     * 探测：total + Range 支持（v5.3.2 双重探测）。
     *
     * 真机日志实锤：夸克 CDN 直链拒绝 HEAD（探测直接失败 → 整任务
     * 失败）。修复：HEAD 失败后用 GET Range: bytes=0-0 探测——
     * Content-Range: bytes 0-0/TOTAL 给出真实总长；两者都失败由
     * 调用方降级单流（contentLength 兜底），下载永不因探测而死。
     * v7.5.0：探测阶段同样过守卫——挑战页/过期直链给出明确日志。
     */
    private fun probeRange(
        client: OkHttpClient,
        url: String,
        referer: String,
        dlCookie: String,
        dlUa: String,
    ): ProbeInfo? {
        // 1. HEAD 探测
        try {
            val request = Request.Builder()
                .url(url)
                .head()
                .apply { if (referer.isNotBlank()) header("Referer", referer) }
                .header("User-Agent", dlUa)
                .apply { if (dlCookie.isNotBlank()) header("Cookie", dlCookie) }
                .build()
            client.newCall(request).execute().use { resp ->
                if (resp.isSuccessful) {
                    val total = resp.header("Content-Length")?.toLongOrNull() ?: -1L
                    val rangeOk = resp.header("Accept-Ranges")?.contains("bytes") == true
                    if (total > 0) return ProbeInfo(total, rangeOk)
                } else if (resp.code == 403 || resp.code == 401) {
                    appLog.warn("download", "HEAD 探测 HTTP ${resp.code}（直链可能已过期）")
                }
            }
        } catch (_: Exception) {
        }
        // 2. GET Range 探测（bytes=0-0，读 Content-Range）
        try {
            val request = Request.Builder()
                .url(url)
                .apply { if (referer.isNotBlank()) header("Referer", referer) }
                .header("User-Agent", dlUa)
                .header("Range", "bytes=0-0")
                .apply { if (dlCookie.isNotBlank()) header("Cookie", dlCookie) }
                .build()
            client.newCall(request).execute().use { resp ->
                val ct = resp.header("Content-Type")
                val peeked = if (resp.body != null &&
                    (DownloadGuard.isTextual(ct) || resp.code != 206)
                ) {
                    readPrefix(resp.body!!.byteStream(), PEEK_BYTES)
                } else {
                    null
                }
                val verdict = DownloadGuard.judge(
                    DownloadGuard.Observation(
                        code = resp.code,
                        contentType = ct,
                        contentRange = resp.header("Content-Range"),
                        contentLength = resp.header("Content-Length")?.toLongOrNull() ?: -1L,
                        rangeStart = 0L,
                        rangeEndInclusive = 0L,
                        cfMitigated = resp.header("cf-mitigated"),
                        bodyPrefix = peeked?.toString(Charsets.UTF_8),
                    )
                )
                if (verdict != DownloadGuard.Verdict.OK &&
                    verdict != DownloadGuard.Verdict.RANGE_IGNORED
                ) {
                    appLog.warn(
                        "download",
                        "Range 探测不可信：${DownloadGuard.describe(verdict)}",
                    )
                }
                if (resp.isSuccessful || resp.code == 206) {
                    // Content-Range: bytes 0-0/1234567
                    val cr = resp.header("Content-Range")
                    val total = cr?.substringAfterLast("/")?.toLongOrNull() ?: -1L
                    val rangeOk = resp.code == 206 || cr != null
                    if (total > 0) return ProbeInfo(total, rangeOk)
                    // 200 全量响应：Content-Length 即总长
                    val cl = resp.header("Content-Length")?.toLongOrNull() ?: -1L
                    if (cl > 0) return ProbeInfo(cl, false)
                }
            }
        } catch (_: Exception) {
        }
        return null
    }

    /** 服务器不支持 Range 的降级单流（v7.5.0：同样守卫 + 直链刷新）。 */
    private suspend fun downloadSingleStream(
        client: OkHttpClient,
        linkPool: LinkPool,
        fileName: String,
        mime: String,
        referer: String,
        cookieOf: () -> String,
        dlUa: String,
        speedTracker: SpeedTracker?,
        budget: ErrorBudget,
        expectsText: Boolean,
    ): Result {
        var attempt = 0
        var refreshes = 0
        while (attempt < MAX_ATTEMPTS) {
            if (isStopped) return fail(fileName)
            budget.await()
            val urls = linkPool.snapshot()
            if (urls.isEmpty()) return fail(fileName)
            val url = urls[0]
            // v7.6.0：每轮现取 Cookie（刷新直链后旧 Cookie 已失效）
            val cookieNow = cookieOf()
            val request = Request.Builder()
                .url(url)
                .apply { if (referer.isNotBlank()) header("Referer", referer) }
                .header("User-Agent", dlUa)
                .apply { if (cookieNow.isNotBlank()) header("Cookie", cookieNow) }
                .build()
            try {
                client.newCall(request).execute().use { resp ->
                    val ct = resp.header("Content-Type")
                    val body = resp.body
                    // 同一流只取一次（重复 byteStream() 会各套一层缓冲丢前缀）
                    val stream = body?.byteStream()
                    val peeked = if (stream != null && DownloadGuard.isTextual(ct)) {
                        readPrefix(stream, PEEK_BYTES)
                    } else {
                        null
                    }
                    val verdict = DownloadGuard.judge(
                        DownloadGuard.Observation(
                            code = resp.code,
                            contentType = ct,
                            contentLength = resp.header("Content-Length")?.toLongOrNull() ?: -1L,
                            cfMitigated = resp.header("cf-mitigated"),
                            bodyPrefix = peeked?.toString(Charsets.UTF_8),
                            expectsText = expectsText,
                        )
                    )
                    if (verdict == DownloadGuard.Verdict.EXPIRED &&
                        refreshes < MAX_REFRESH_PER_BLOCK && linkPool.refresh()
                    ) {
                        refreshes++
                        attempt++
                        appLog.warn("download", "单流直链过期 → 已刷新，重试")
                        // 不写 continue（inline lambda 内非法）——结束本轮
                        // 响应处理后由 while 进入下一轮（新链已就位）
                        return@use
                    }
                    if (!resp.isSuccessful) {
                        budget.onFailure()
                        attempt++
                        appLog.error("download", "单流 HTTP ${resp.code}（${DownloadGuard.describe(verdict)}）：$fileName")
                        delay(BACKOFF_MS[minOf(attempt, BACKOFF_MS.size - 1)])
                        return@use
                    }
                    if (verdict == DownloadGuard.Verdict.CHALLENGE) {
                        budget.onFailure()
                        appLog.error(
                            "download",
                            "单流命中验证挑战页：$fileName——请到「账号」页重新登录该网盘",
                        )
                        return fail(fileName)
                    }
                    if (stream == null) return fail(fileName)
                    val total = body?.contentLength() ?: -1L
                    val output = writer.create(fileName, mime, FolderCrawler.dirPart(relativePath))
                    val buf = ByteArray(COPY_BUF)
                    var written = 0L
                    try {
                        val input = StallGuardInputStream(stream, STALL_MS)
                        peeked?.let {
                            output.stream.write(it)
                            written += it.size
                        }
                        while (true) {
                            if (isStopped) {
                                output.abort()
                                return fail(fileName)
                            }
                            val n = input.read(buf)
                            if (n < 0) break
                            output.stream.write(buf, 0, n)
                            written += n
                            speedTracker?.add(n.toLong())
                            if (total > 0) {
                                reportProgress(written, total, speedTracker?.rate() ?: 0L)
                            }
                        }
                        output.finish()
                        budget.onSuccess()
                        appLog.info("download", "完成（单流）：$fileName")
                        return Result.success(
                            androidx.work.workDataOf(
                                MockDownloadWorker.KEY_FILE_NAME to fileName,
                                MockDownloadWorker.KEY_BYTES to written,
                                MockDownloadWorker.KEY_TOTAL to if (total > 0) total else written,
                                KEY_SPEED to (speedTracker?.rate() ?: 0L),
                            )
                        )
                    } catch (e: Exception) {
                        output.abort()
                        budget.onFailure()
                        attempt++
                        appLog.warn(
                            "download",
                            "单流中断（${e.message?.take(40)}）重试 $attempt/$MAX_ATTEMPTS",
                        )
                        delay(BACKOFF_MS[minOf(attempt, BACKOFF_MS.size - 1)])
                    }
                }
            } catch (e: Exception) {
                if (isStopped) return fail(fileName)
                budget.onFailure()
                attempt++
                if (attempt >= MAX_ATTEMPTS) {
                    appLog.error("download", "单流失败：$fileName——${e.message?.take(60)}")
                    return fail(fileName)
                }
                delay(BACKOFF_MS[minOf(attempt, BACKOFF_MS.size - 1)])
            }
        }
        return fail(fileName)
    }

    // ---- v7.5.0：直链池（过期刷新 + 轮换） ----

    /**
     * 直链池。
     *
     * 直链会过期（夸克 URL 带 e= 时间戳、百度 locatedownload 签名有时效），
     * 大文件多线程下载耗时数分钟到数十分钟，中途过期是**必然**而非
     * 偶发。过期后唯一正解是回原网盘重新解析——本类负责：
     * - 线程安全持有当前直链集合（AtomicReference）
     * - 串行化刷新（Mutex + 最小刷新间隔，防止 N 个 worker 同时打
     *   网盘接口触发风控）
     * - 轮换（RANGE_IGNORED 时换一条链试）
     */
    private class LinkPool(
        initial: List<String>,
        private val fid: String,
        private val panKey: String,
        private val repos: org.panboost.core.domain.DriveRepositoryProvider,
        private val log: AppLog,
        /** 刷新前回调：让 Cookie 缓存立即失效（v7.6.0）。 */
        private val invalidateCookie: () -> Unit = {},
    ) {
        private val urls = java.util.concurrent.atomic.AtomicReference(initial)
        private val mutex = Mutex()
        private val lastRefreshAt = AtomicLong(0L)
        private val refreshCount = AtomicInteger(0)
        /** v0.18：上次**扩容**时刻（与刷新分开计——刷新是换链，扩容是加节点）。 */
        private val lastExpandAtMs = AtomicLong(Long.MIN_VALUE)

        /**
         * 直链批次代号（v7.6.0）。
         *
         * 慢链黑名单是按"链序号"记的，而链序号只在同一批直链内有意义。
         * 刷新后 `urls` 整体换新，旧序号指向的已是完全不同的 CDN 节点
         * ——若不清空，新链会被旧记录误杀，多链并行直接退化成单链。
         */
        private val epochRef = AtomicInteger(0)

        /** epoch → 被判为慢的链序号。 */
        private val slowByEpoch =
            java.util.concurrent.ConcurrentHashMap<Int, MutableSet<Int>>()

        fun snapshot(): List<String> = urls.get()

        fun epoch(): Int = epochRef.get()

        /** 当前持有的独立 CDN 节点数（直链条数）。 */
        fun nodeCount(): Int = urls.get().size

        /** v0.18：上次扩容时刻（毫秒），供 [NodeScalingPolicy] 判节奏。 */
        fun lastExpandAt(): Long = lastExpandAtMs.get()

        /**
         * v0.18：**增量扩链**——追加新的独立 CDN 节点直链。
         *
         * ## 为什么是「追加」而不是「替换」
         *
         * 直链数 = 独立 CDN 节点数 = 总吞吐的倍数（总吞吐 ≈ N × 单节点吞吐）。
         * 真机日志：512 并发摊到 4 个节点上，每节点 128 路过度订阅，
         * 单连接被压到 7~10 KB/s，总速卡在 1.1 MB/s——瓶颈是**节点数**
         * 而不是连接数，追加节点才是提速正路。
         *
         * 追加而非替换还有一个关键好处：**慢链黑名单的索引语义不变**
         * （旧序号仍指向同一条链），所以不需要作废 epoch——若走
         * `refresh()` 的整体替换路径，旧记录会把新链误杀，多链直接
         * 退化成单链。
         *
         * @param count 希望新增的条数（实际返回可能少于请求数——API
         *   可能返回重复节点）
         * @return 实际新增的条数
         */
        suspend fun expand(count: Int): Int {
            if (count <= 0) return 0
            if (fid.isBlank() || panKey.isBlank()) return 0
            val repo = repos.forPan(panKey) ?: return 0
            return mutex.withLock {
                val cur = urls.get()
                val fresh = try {
                    repo.getDownloadUrls(fid, count)
                } catch (e: Exception) {
                    log.warn("download", "直链扩容失败：${e.message?.take(60)}")
                    emptyList()
                }
                // 只保留 http(s) 且此前没有的——重复节点不算新增
                val added = fresh.filter { it.startsWith("http") && !cur.contains(it) }
                if (added.isEmpty()) {
                    log.info(
                        "download",
                        "直链扩容：未获得新 CDN 节点（该网盘/该文件不提供多节点）——停止扩容",
                    )
                    return@withLock 0
                }
                urls.set(cur + added)
                lastExpandAtMs.set(System.currentTimeMillis())
                log.info(
                    "download",
                    "直链扩容：${cur.size} → ${cur.size + added.size} 个 CDN 节点" +
                        "（总吞吐上限随之提升）",
                )
                added.size
            }
        }

        fun isSlow(epoch: Int, idx: Int): Boolean =
            slowByEpoch[epoch]?.contains(idx) == true

        /** @return true 表示本次是新登记（调用方据此打日志）。 */
        fun markSlow(epoch: Int, idx: Int): Boolean =
            slowByEpoch.getOrPut(epoch) {
                java.util.concurrent.ConcurrentHashMap.newKeySet()
            }.add(idx)

        /** 换链：把当前集合整体后移一位（BAD_RANGE 时避免死磕同一条链）。 */
        fun rotate(offset: Int) {
            val cur = urls.get()
            if (cur.size <= 1) return
            val shift = ((offset % cur.size) + cur.size) % cur.size
            if (shift == 0) return
            urls.set(cur.drop(shift) + cur.take(shift))
        }

        /**
         * 回原网盘重解析直链。
         *
         * v7.6.0：刷新前先让 Cookie 缓存失效。夸克系的直链签名材料含
         * `__puus`（服务端会周期性轮换），只换 URL 不换 Cookie 等于
         * 用旧钥匙开新锁——新链会立即再 403。
         *
         * @return true 表示拿到了新链（可立即重试）
         */
        suspend fun refresh(): Boolean {
            if (fid.isBlank() || panKey.isBlank()) return false
            val repo = repos.forPan(panKey) ?: return false
            return mutex.withLock {
                // 双检：排队等锁期间别人已刷过，直接用新的
                val since = System.currentTimeMillis() - lastRefreshAt.get()
                if (since in 0 until REFRESH_MIN_INTERVAL_MS && refreshCount.get() > 0) {
                    return@withLock true
                }
                try {
                    // 关键顺序：先作废 Cookie 缓存，再调 API——API 层自己
                    // 会读实时罐，这样签出来的新链与之后下载用的 Cookie
                    // 是同一份会话
                    invalidateCookie()
                    // v0.18：刷新时取链数与**当前节点数对齐**——刷新是
                    // 「换一批链」，不该把已经扩到 16 个节点的状态打回 4 个
                    // （否则一次直链过期就把并行度清零，总速立刻掉下来）。
                    val keep = urls.get().size.coerceAtLeast(1)
                    val fresh = repo.getDownloadUrls(fid, keep)
                        .filter { it.startsWith("http") }
                    if (fresh.isEmpty()) {
                        log.warn("download", "直链刷新返回空（登录态可能失效）")
                        return@withLock false
                    }
                    urls.set(fresh)
                    // 新批次：旧黑名单整批作废
                    epochRef.incrementAndGet()
                    lastRefreshAt.set(System.currentTimeMillis())
                    val n = refreshCount.incrementAndGet()
                    log.info("download", "直链已刷新（第 $n 次）：${fresh.size} 条新链，慢链记录已重置")
                    true
                } catch (e: Exception) {
                    log.warn("download", "直链刷新失败：${e.message?.take(60)}")
                    false
                }
            }
        }
    }

    // ---- v7.7.0：慢连接抢占 ----

    /**
     * 慢连接被主动掐断（语义是「换连接」而不是「失败」）。
     *
     * 刻意继承 [IOException]：OkHttp 在 Call 被 cancel 时抛的就是 IOException，
     * 用同一个异常族接住最自然。调用方必须**区分对待**——不退避、
     * 不计错误预算、不拉黑直链，只是从已收字节换一条新连接。
     */
    private class PreemptedException : IOException("慢连接抢占")

    /**
     * 服务端忽略 Range（返回 200 全量）——分块模型整体失效。
     *
     * 语义是「换模型」而不是「换链」：换链、退避、加并发都不会让
     * 一个不支持 Range 的端点支持 Range。抛出后由 doWork 统一改成
     * 单流下载。
     */
    private class RangeUnsupportedException(msg: String) : IOException(msg)

    /**
     * 一个在飞分片的采样状态（[ChunkPreemptor] 的输入）。
     *
     * [call] 必须登记：只看标志位的话，连接被 CDN 挂住时 `read()` 一直阻塞，
     * 读循环根本轮不到检查标志——YunX 的真机日志里就是「记了抢占但那条
     * 连接一直不换」。**真正生效的前提是主动 cancel 这条 Call。**
     */
    private class BlockSlot(val key: String, val size: Long) {
        @Volatile
        private var call: okhttp3.Call? = null
        val received = AtomicLong(0)
        val preempt = AtomicBoolean(false)
        private val startedAtMs = System.currentTimeMillis()
        private var preemptCount = 0
        private var lastPreemptAtMs = 0L
        private var lastSampleBytes = 0L
        private var lastSampleAtMs = System.currentTimeMillis()
        private var lastBps = 0L

        fun bind(c: okhttp3.Call) {
            call = c
        }

        /** 刷新瞬时速度并产出采样快照（只由看门狗协程调用）。 */
        fun sample(nowMs: Long): InflightSample {
            val bytes = received.get()
            val dt = (nowMs - lastSampleAtMs).coerceAtLeast(1L)
            lastBps = (bytes - lastSampleBytes).coerceAtLeast(0L) * 1000L / dt
            lastSampleBytes = bytes
            lastSampleAtMs = nowMs
            return InflightSample(
                key = key,
                received = bytes,
                size = size,
                ageMs = nowMs - startedAtMs,
                lastBps = lastBps,
                preemptCount = preemptCount,
                lastPreemptAtMs = lastPreemptAtMs,
            )
        }

        /** 置位 + 主动掐断连接（只置位无效，见类注释）。 */
        fun markPreempt() {
            preemptCount++
            lastPreemptAtMs = System.currentTimeMillis()
            preempt.set(true)
            runCatching { call?.cancel() }
        }

        fun describe(nowMs: Long): String =
            "片$key 已收${received.get() / 1024}KB/${size / 1024}KB " +
                "瞬时${lastBps / 1024}KB/s 已跑${(nowMs - startedAtMs) / 1000}s " +
                "第$preemptCount/${ChunkPreemptor.MAX_PER_CHUNK}次"
    }

    // ---- v7.5.0：全局错误预算 ----

    /**
     * 全局错误预算（跨 worker 共享）。
     *
     * 多线程下载最怕"重试风暴"：512 个 worker 同时失败同时重试，
     * 把限流打成封禁。连续失败达到阈值即进入全局冷却，所有 worker
     * 一起等待——与 wget 的全局重试预算同思路，但阈值按并发规模放大。
     */
    private class ErrorBudget {
        private val consecutive = AtomicInteger(0)
        private val openUntil = AtomicLong(0L)

        fun onSuccess() {
            if (consecutive.get() != 0) consecutive.set(0)
        }

        /** 记一次失败；返回 true 表示本轮触发了全局冷却。 */
        fun onFailure(): Boolean {
            val n = consecutive.incrementAndGet()
            if (n < BUDGET_THRESHOLD) return false
            val rounds = n / BUDGET_THRESHOLD
            val cooldown = minOf(
                BUDGET_MAX_COOLDOWN_MS,
                BUDGET_BASE_COOLDOWN_MS * rounds,
            )
            openUntil.set(System.currentTimeMillis() + cooldown)
            consecutive.set(0)
            return true
        }

        /** 若处于冷却期则挂起（所有 worker 生效）。 */
        suspend fun await() {
            val wait = openUntil.get() - System.currentTimeMillis()
            if (wait > 0) delay(wait)
        }
    }

    /**
     * 僵尸连接看门狗（v7.5.0）。
     *
     * OkHttp 的 readTimeout 只在"完全无字节"时触发，而某些 CDN 会
     * 每 30s 吐 1 字节吊住连接（限速排队）。本流在每次 read 后检查
     * 距上次有效字节的时间，超过 [stallMs] 主动抛错——外层按块内
     * 续传重连，不丢已下数据。
     */
    private class StallGuardInputStream(
        private val delegate: InputStream,
        private val stallMs: Long,
    ) : InputStream() {
        private var lastProgressAt = System.currentTimeMillis()

        override fun read(): Int {
            val b = delegate.read()
            val now = System.currentTimeMillis()
            if (b >= 0) lastProgressAt = now
            else checkStall(now)
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val n = delegate.read(b, off, len)
            val now = System.currentTimeMillis()
            if (n > 0) {
                lastProgressAt = now
            } else {
                checkStall(now)
            }
            return n
        }

        private fun checkStall(now: Long) {
            if (now - lastProgressAt > stallMs) {
                throw IOException("块内 ${stallMs / 1000}s 无进展（僵尸连接已击杀）")
            }
        }

        override fun close() = delegate.close()
    }

    // ---- 通知（v7.3.0：点按跳转 + 完成通知）----

    /**
     * 主界面跳转 PendingIntent（通知点按）。
     *
     * v7.3.0：包管理器取启动 Intent（getLaunchIntentForPackage）——
     * data 层无法引用 app 层 MainActivity（依赖方向：app→data），
     * 包名启动 Intent 零类引用同效果（系统定位 launcher Activity）。
     */
    private fun mainPendingIntent(): android.app.PendingIntent? {
        return try {
            val intent = appContext.packageManager
                .getLaunchIntentForPackage(appContext.packageName)
                ?: return null
            intent.flags = (
                android.content.Intent.FLAG_ACTIVITY_NEW_TASK
                    or android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP
                )
            android.app.PendingIntent.getActivity(
                appContext, 0, intent,
                (
                    android.app.PendingIntent.FLAG_IMMUTABLE
                        or android.app.PendingIntent.FLAG_UPDATE_CURRENT
                    ),
            )
        } catch (_: Exception) {
            null
        }
    }

    /** 完成通知（前台服务停止后仍可见；点按跳 App）。 */
    private fun notifyDone(fileName: String, total: Long) {
        try {
            val nm = appContext.getSystemService(Context.NOTIFICATION_SERVICE)
                as NotificationManager
            val text = if (total > 0) {
                "已完成 ${fmt(total)} —— 点击查看"
            } else {
                "下载完成 —— 点击查看"
            }
            val n = NotificationCompat.Builder(appContext, CHANNEL_ID)
                .setContentTitle("✓ $fileName")
                .setContentText(text)
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setAutoCancel(true)
                .setContentIntent(mainPendingIntent())
                .build()
            nm.notify(DONE_NOTIF_BASE + id.hashCode() % 1000, n)
        } catch (_: Exception) {
        }
    }

    // ---- 前台通知 ----

    private fun createForegroundInfo(done: Long, total: Long): ForegroundInfo {
        val nm = appContext.getSystemService(Context.NOTIFICATION_SERVICE)
            as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID, "下载任务",
                    NotificationManager.IMPORTANCE_LOW,
                )
            )
        }
        val text = if (total > 0) "$done/$total 字节" else "正在下载"
        val notification: Notification =
            NotificationCompat.Builder(appContext, CHANNEL_ID)
                .setContentTitle("PanBoost 下载中")
                .setContentText(text)
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                // v7.3.0：点通知跳 App（ROADMAP P3#16）
                .setContentIntent(mainPendingIntent())
                .build()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(
                NOTIF_ID, notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
        } else {
            ForegroundInfo(NOTIF_ID, notification)
        }
    }

    // ---- v6.2.0：网盘无关下载上下文 ----

    /** panKey 直查 + URL 域反查兜底。 */
    private fun panFor(panKey: String?, url: String) =
        org.panboost.core.domain.PanCatalog.byKey(panKey ?: "")
            ?: org.panboost.core.domain.PanCatalog.byShareUrl(url)
            ?: kotlin.run {
                val host = try {
                    java.net.URI(url).host.orEmpty()
                } catch (_: Exception) {
                    ""
                }
                if (host.isEmpty()) null
                else org.panboost.core.domain.PanCatalog.all.firstOrNull { pan ->
                    pan.domains.any { host == it || host.endsWith(".$it") }
                }
            }

    // v7.6.0：panCookie() 已迁出为 LiveCookieProvider——下载过程中
    // 必须能重读 Cookie（__puus 会被服务端轮换），一次性快照不再够用。

    /** 目标文件是否文本类型（挑战页判定用）。 */
    private fun expectsText(mime: String): Boolean {
        val m = mime.lowercase()
        return m.startsWith("text/") || m.contains("json") || m.contains("xml")
    }

    /** 读响应体前 n 字节（不消费后续流——调用方继续从同一流读）。 */
    private fun readPrefix(input: InputStream, n: Int): ByteArray? {
        return try {
            val buf = ByteArray(n)
            var off = 0
            while (off < n) {
                val r = input.read(buf, off, n - off)
                if (r < 0) break
                off += r
            }
            if (off <= 0) null else buf.copyOf(off)
        } catch (_: Exception) {
            null
        }
    }

    /** 滑动窗口速率；按实际读取累计，窗口内最多每 100ms 留一个样本。 */
    private class SpeedTracker {
        private val samples = ArrayDeque<Pair<Long, Long>>(64)
        private var totalBytes = 0L

        fun add(deltaBytes: Long) {
            if (deltaBytes <= 0) return
            synchronized(samples) {
                totalBytes += deltaBytes
                val now = System.currentTimeMillis()
                val last = samples.lastOrNull()
                when {
                    last == null -> samples.addLast(now to totalBytes)
                    now - last.first >= 100L -> samples.addLast(now to totalBytes)
                    samples.size > 1 -> {
                        // 合并高频读取样本，但必须保留窗口起点，避免 dt 永远为零。
                        samples.removeLast()
                        samples.addLast(now to totalBytes)
                    }
                }
                while (samples.size > 2 &&
                    now - samples.first().first > 5_000
                ) samples.removeFirst()
            }
        }

        fun rate(): Long = synchronized(samples) {
            val first = samples.firstOrNull() ?: return 0L
            val last = samples.lastOrNull() ?: return 0L
            val dt = (last.first - first.first) / 1000.0
            if (dt < 0.5) return 0L
            ((last.second - first.second) / dt).toLong()
        }
    }

    private fun fmt(bps: Long): String = when {
        bps >= 1024 * 1024 -> "%.1fMB".format(bps / 1024f / 1024f)
        bps >= 1024 -> "%dKB".format(bps / 1024)
        else -> "${bps}B"
    }

    private data class ProbeInfo(val total: Long, val rangeOk: Boolean)

    companion object {
        const val KEY_URL = "url"
        const val KEY_REFERER = "referer"
        const val KEY_PAN = "pan"
        const val KEY_URLS = "urls"
        const val KEY_THREADS = "threads"
        const val KEY_SPEED = "speed"

        /** v7.5.0：网盘文件 id（直链过期重解析用）。 */
        const val KEY_FID = "fid"

        /** v8.2.0：整夹下载相对路径（含子目录）。 */
        const val KEY_RELATIVE_PATH = "relativePath"

        /**
         * v7.8.0：稳定任务 id（分片目录名 + 续传凭据）。
         *
         * 必须是 DownloadTask.id 而不是 WorkManager 的 work id：重试
         * 会新建 work（新 id），只有 DownloadTask.id 跨重试不变。
         */
        const val KEY_TASK_ID = "taskId"

        /** auto 哨兵（UI 选择器 "auto"）。 */
        const val AUTO_THREADS = 0

        /**
         * 默认并发：v8.1.0 由 512 下调为 32（对齐云析 CYQawa/YunX 真机验证档位）。
         *
         * 512 路并发 Range 打下去，网盘 CDN 的软阈值会把大量请求降级成 200 全量，
         * 触发 DownloadGuard 的 RANGE_IGNORED → 整任务降级单流 → 实测塌到 258KB/s。
         * 云析默认 32、最高 512（用户主动选才开），真机可稳定跑满。用户仍可手动选高档。
         */
        const val DEFAULT_THREADS = 32
        const val MAX_THREADS = 1024
        const val SMALL_FILE_THREADS = 16
        const val AUTO_MAX_THREADS = 512

        // v0.17（云析实证）块模型常量：
        // BLOCKS_PER_WORKER=8 = 任务池盈余倍数（不是每 worker 固定 8 块，
        // 而是 wanted=max(分档基数, 线程×8)，worker 循环领取，慢片被盈余覆盖）。
        const val BLOCKS_PER_WORKER = 8
        /** v0.17：块数硬上限（云析同款 512）——再多 Range 请求开销反噬。 */
        const val MAX_CHUNKS = 4096
        const val AUTO_TUNE_MIN_BYTES = 64L * 1024 * 1024
        // v7.4.0：auto 三档分档阈值与线程数
        const val AUTO_SMALL_FILE_BYTES = 4L * 1024 * 1024
        const val AUTO_TINY_THREADS = 8
        const val AUTO_MID_THREADS = 32
        const val AUTO_TUNE_GAIN_THRESHOLD = 1.5

        // v7.5.0：单块最大尝试次数（旧 3 次对过期直链不够——刷新后
        // 还需一次成功机会）
        const val MAX_ATTEMPTS = 4

        /** v8.3.0：任务级自动重试次数（块级重试仍耗尽后由 WorkManager 重跑整个任务）。 */
        const val MAX_TASK_RETRIES = 3

        /**
         * 累计多少块命中「Range 被忽略」才判定整条链不支持分块。
         *
         * v8.1.0 由 2 上调为 3（对齐云析 RANGE_IGNORED_TOLERANCE）：
         * 网盘 CDN 把并发 Range 降级成 200 是**偶发中间态**，不是这条链
         * 永久不支持分块。容忍 2 太激进——只要两路撞上就整任务降级单流，
         * 这正是 512 并发时速度塌到 258KB/s 的直接推手。云析容忍 3 次、
         * 且降级前继续领新片，真机从未误降级。
         */
        const val RANGE_IGNORED_TOLERANCE = 3

        /** v7.8.0：分片目录保留期（超期且未再动过即回收）。 */
        const val STALE_PARTS_MS = 7L * 24 * 60 * 60 * 1000

        /** 单块内允许的直链刷新次数（防刷新风暴打网盘接口）。 */
        const val MAX_REFRESH_PER_BLOCK = 2

        /** 两次直链刷新的最小间隔（多 worker 排队时复用同一批新链）。 */
        const val REFRESH_MIN_INTERVAL_MS = 3_000L

        /**
         * v7.7.0：错峰建连——第 i 个 worker 首次请求前延迟
         * `min(i, STAGGER_CAP) × STAGGER_MS`。
         *
         * 512 路同时握手 = 瞬间 512 次 TCP+TLS 建连，路由器与网卡在这里
         * 排队，用户体感是"一开始卡住、速度曲线一蹦一蹦"；对风控而言
         * 也是一个非常好认的自动化特征（真人浏览器不会同时开 512 条连接）。
         */
        const val STAGGER_CAP = 8
        const val STAGGER_MS = 25L

        /** 退避序列（毫秒）。 */
        val BACKOFF_MS = longArrayOf(800, 2_000, 5_000, 10_000)

        /** 挑战页退避（比普通退避长——需要用户干预或风控自然过期）。 */
        const val CHALLENGE_BACKOFF_MS = 5_000L

        /** 全局错误预算：连续失败多少块进入冷却。 */
        const val BUDGET_THRESHOLD = 24
        const val BUDGET_BASE_COOLDOWN_MS = 2_000L
        const val BUDGET_MAX_COOLDOWN_MS = 30_000L

        /** 僵尸连接判定：块内多少毫秒无有效字节即击杀。 */
        const val STALL_MS = 45_000L

        /** 挑战页嗅探字节数。 */
        const val PEEK_BYTES = 512

        /** 块读超时（与看门狗同量级）。 */
        const val READ_TIMEOUT_S = 45L

        // v6.0.0：并发收敛 8——OpenList(25217★) quark_uc 驱动实战
        const val SLOW_START = 16

        /** v7.6.0：AIMD 下限（撞墙再狠也留这么多并发，否则吞吐归零）。 */
        const val AIMD_FLOOR = 8

        // v8.2.0：慢链判定迁移到 SlowLinkJudge（按并发摊薄缩放）。
        // 旧的固定 64KB/s 阈值会在高并发下误杀正常链（见日志 #35），已废弃。

        // v5.5.0：进度上报节流（WorkManager IPC 隐性开销）
        const val REPORT_INTERVAL_MS = 400L

        // v6.2.1：进度日志周期
        const val PROGRESS_LOG_MS = 5_000L

        private val JITTER_MS = 0L..40L

        /**
         * 非夸克系网盘的下载 UA（v7.6.0：桌面 → 移动端）。
         *
         * 旧值是 Windows 桌面 Chrome。问题不在"像不像浏览器"，而在
         * **自相矛盾**：OkHttp 的 TLS 指纹是 BoringSSL（无 GREASE、
         * cipher 顺序与 Chrome 不同、无 ECH），出口 IP 是移动网络，
         * 却声称自己是 Windows 桌面 Chrome 并附上
         * `sec-ch-ua-platform: "Windows"`。三者互斥的组合本身就是
         * 最强的一类自动化特征。
         *
         * 改成移动端 Chrome 后：UA 与"Android 上的 BoringSSL"自洽，
         * PersonaInterceptor 也会据此发 `?1` / "Android" 的 client
         * hints（见该类的 UA 推导逻辑）。
         */
        const val MOBILE_UA =
            "Mozilla/5.0 (Linux; Android 14; Pixel 7) AppleWebKit/537.36 " +
                    "(KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"

        /**
         * 百度下载专用 UA（v0.13——OpenList baidu_netdisk linkOfficial
         * 规格：`User-Agent: pan.baidu.com`）。
         *
         * 百度 dlink 的速度分级按 UA 走：`pan.baidu.com` 是官方
         * 客户端语义，走正常速度通道；浏览器 UA 会被当作"网页
         * 预览"降速。不带浏览器 Referer/Sec-Fetch 系头——官方
         * 客户端本就不发，带上反而是矛盾特征。
         */
        const val BAIDU_DL_UA = "pan.baidu.com"
        private const val CHANNEL_ID = "panboost_download"
        private const val NOTIF_ID = 1001
        private const val DONE_NOTIF_BASE = 2000
        private const val COPY_BUF = 100 * 1024
    }
}
