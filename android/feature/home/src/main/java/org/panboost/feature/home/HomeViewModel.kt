package org.panboost.feature.home

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.panboost.core.domain.AccountEntry
import org.panboost.core.domain.AccountRepository
import org.panboost.core.domain.DriveFile
import org.panboost.core.domain.DriveRepository
import org.panboost.core.domain.DownloadRepository
import org.panboost.core.domain.DownloadTask
import org.panboost.core.domain.FolderCrawler
import org.panboost.core.domain.PanCapabilities
import org.panboost.core.domain.PanCatalog
import org.panboost.core.domain.PanSelection
import java.util.UUID
import javax.inject.Inject

/**
 * 首屏 ViewModel（v5.2.0 网盘选择层；v0.3 修复默认请求串盘）。
 *
 * 账号账簿是网盘选择的唯一事实来源：进入页面时等第一帧账号流，
 * 自动落到第一个已登录网盘；一个都没有就不打任何网盘 API，
 * 只显示"请先登录"。用户在「账号」页新登录/删除 Cookie 后，
 * 本页回到前台也会经提示符流自动纠正当前网盘。
 */
@HiltViewModel
class HomeViewModel @Inject constructor(
    private val quarkDrive: org.panboost.core.network.QuarkDriveRepository,
    private val ucDrive: org.panboost.core.network.UcDriveRepository,
    private val tianyiDrive: org.panboost.core.network.TianyiDriveRepository,
    private val lanzouDrive: org.panboost.core.network.LanzouDriveRepository,
    private val baiduDrive: org.panboost.core.network.BaiduDriveRepository,
    private val alipanDrive: org.panboost.core.network.AliDriveRepository,
    private val xunleiDrive: org.panboost.core.network.XunleiDriveRepository,
    private val pan123Drive: org.panboost.core.network.Pan123DriveRepository,
    private val downloadRepository: DownloadRepository,
    private val accountRepository: AccountRepository,
) : ViewModel() {

    /** 当前选中网盘的仓库；未接入浏览的网盘返回 null（UI 已守卫）。 */
    private fun driveRepository(panKey: String): DriveRepository? = when (panKey) {
        "quark" -> quarkDrive
        "uc" -> ucDrive
        "tianyi" -> tianyiDrive
        "lanzou" -> lanzouDrive
        "baidu" -> baiduDrive
        "alipan" -> alipanDrive
        "xunlei" -> xunleiDrive
        "pan123" -> pan123Drive
        else -> null
    }

    private val accounts = MutableStateFlow<List<AccountEntry>>(emptyList())
    private val selectedPan = MutableStateFlow("")
    private val panel = MutableStateFlow(HomeUiState())
    private var initialLoadDone = false

    val uiState: StateFlow<HomeUiState> = combine(
        panel,
        accounts,
        selectedPan,
    ) { p, entries, sel ->
        val available = entries.filter { it.hasCookie || it.hasToken }
        p.copy(
            availablePans = available,
            selectedPan = PanSelection.resolve(sel, available.map { it.pan.key }),
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = HomeUiState(),
    )

    init {
        viewModelScope.launch {
            accountRepository.observeAll().collect { entries ->
                accounts.value = entries
                val available = entries.filter { it.hasCookie || it.hasToken }.map { it.pan.key }
                val resolved = PanSelection.resolve(selectedPan.value, available)
                if (resolved != selectedPan.value) {
                    selectedPan.value = resolved
                    panel.update {
                        it.copy(
                            path = listOf(Breadcrumb("0", "我的网盘")),
                            files = emptyList(),
                            error = null,
                        )
                    }
                    initialLoadDone = false
                }
                if (!initialLoadDone) {
                    initialLoadDone = true
                    load(panel.value.currentFid)
                }
            }
        }
    }

    fun onIntent(intent: HomeIntent) {
        when (intent) {
            HomeIntent.Refresh -> load(panel.value.currentFid)
            is HomeIntent.SelectPan -> selectPan(intent.panKey)
            is HomeIntent.OpenDir -> openDir(intent.dir)
            HomeIntent.NavigateUp -> navigateUp()
            is HomeIntent.DownloadFile -> downloadFile(intent.file)
            is HomeIntent.DownloadFolder -> downloadFolder(intent.dir)
            HomeIntent.SnackbarShown -> panel.update { it.copy(snackbar = null) }
        }
    }

    private fun selectPan(panKey: String) {
        if (panKey == selectedPan.value) return
        if (accounts.value.none { it.pan.key == panKey && (it.hasCookie || it.hasToken) }) {
            panel.update {
                it.copy(error = "「${PanCatalog.byKey(panKey)?.name ?: panKey}」未登录——请到「账号」页登录或粘贴 Cookie")
            }
            return
        }
        selectedPan.value = panKey
        initialLoadDone = true
        panel.update {
            it.copy(
                path = listOf(Breadcrumb("0", "我的网盘")),
                files = emptyList(),
                error = null,
            )
        }
        load("0")
    }

    private fun load(fid: String) {
        if (panel.value.loading) return  // 防抖
        val panKey = selectedPan.value
        if (panKey.isBlank()) {
            panel.update {
                it.copy(
                    loading = false,
                    files = emptyList(),
                    error = "还没有登录任何网盘——请到「账号」页登录或粘贴 Cookie",
                )
            }
            return
        }
        if (accounts.value.none { it.pan.key == panKey && (it.hasCookie || it.hasToken) }) {
            panel.update {
                it.copy(
                    loading = false,
                    files = emptyList(),
                    error = "「${PanCatalog.byKey(panKey)?.name ?: panKey}」未登录——请到「账号」页登录或粘贴 Cookie",
                )
            }
            return
        }
        // 未接浏览 API 的网盘（Cookie 已存）：UI 显示占位，不发请求。
        if (!PanCapabilities.isBrowsable(panKey) || driveRepository(panKey) == null) {
            panel.update { it.copy(loading = false, files = emptyList(), error = null) }
            return
        }
        panel.update { it.copy(loading = true, error = null) }
        val repo = driveRepository(panKey)
        if (repo == null) {
            panel.update { it.copy(loading = false, files = emptyList(), error = null) }
            return
        }
        viewModelScope.launch {
            try {
                val files = repo.listFiles(fid)
                panel.update { it.copy(loading = false, files = files) }
            } catch (e: Exception) {
                panel.update {
                    it.copy(
                        loading = false,
                        error = e.message?.take(120)
                            ?: "加载失败（${e.javaClass.simpleName}）",
                    )
                }
            }
        }
    }

    private fun openDir(dir: DriveFile) {
        panel.update {
            it.copy(path = it.path + Breadcrumb(dir.fid, dir.name))
        }
        load(dir.fid)
    }

    private fun navigateUp() {
        val state = panel.value
        if (state.path.size <= 1) return
        panel.update { it.copy(path = state.path.dropLast(1)) }
        load(panel.value.currentFid)
    }

    private fun downloadFile(file: DriveFile) {
        val state = panel.value
        if (state.downloading != null) return
        val repo = driveRepository(selectedPan.value)
        if (repo == null) {
            panel.update {
                it.copy(snackbar = "「${PanCatalog.byKey(selectedPan.value)?.name ?: selectedPan.value}」的浏览下载尚未接入")
            }
            return
        }
        panel.update { it.copy(downloading = file) }
        viewModelScope.launch {
            try {
                // v0.18：初始取 8 条直链（=8 个独立 CDN 节点）。
                // 直链数 = 独立带宽源数量，总吞吐 ≈ N × 单节点吞吐——
                // 过去只取 4 条，512 连接全压 4 个节点（每节点 128 路），
                // 单连接被摊到 7KB/s。8 条是「秒开 + 不撞 API 节流」的平衡点，
                // 后续由 worker 的节点扩容协程按需补到目标节点数。
                val urls = repo.getDownloadUrls(file.fid, INITIAL_LINKS)
                if (urls.isEmpty()) {
                    throw IllegalStateException("直链解析失败（空响应）")
                }
                downloadRepository.enqueue(
                    DownloadTask(
                        id = UUID.randomUUID().toString(),
                        url = urls[0],
                        extraUrls = urls.drop(1),
                        fileName = file.name,
                        mimeType = guessMime(file.name),
                        totalBytes = file.size,
                        panKey = selectedPan.value,
                        fid = file.fid,
                    )
                )
                panel.update {
                    it.copy(
                        downloading = null,
                        snackbar = "已开始下载「${file.name}」——到下载页查看进度",
                    )
                }
            } catch (e: Exception) {
                panel.update {
                    it.copy(
                        downloading = null,
                        snackbar = "获取直链失败：${e.message?.take(60)}",
                    )
                }
            }
        }
    }

    /**
     * v8.2.0：整夹下载——递归展开文件夹，逐文件取直链并入队，
     * 每个任务携带相对路径，落盘时重建原目录结构。
     */
    private fun downloadFolder(dir: DriveFile) {
        if (panel.value.expandingFolder != null) return
        val repo = driveRepository(selectedPan.value)
        if (repo == null) {
            panel.update {
                it.copy(snackbar = "「${PanCatalog.byKey(selectedPan.value)?.name ?: selectedPan.value}」的浏览下载尚未接入")
            }
            return
        }
        panel.update { it.copy(expandingFolder = dir.name) }
        viewModelScope.launch {
            try {
                val crawled = FolderCrawler.crawl(dir.fid) {
                    repo.listFiles(it)
                }
                if (crawled.error != null) {
                    throw IllegalStateException(crawled.error)
                }
                if (crawled.files.isEmpty()) {
                    panel.update {
                        it.copy(
                            expandingFolder = null,
                            snackbar = "「${dir.name}」是空文件夹",
                        )
                    }
                    return@launch
                }
                var ok = 0
                var failed = 0
                for (discovered in crawled.files) {
                    val file = discovered.file
                    try {
                        val urls = repo.getDownloadUrls(file.fid, INITIAL_LINKS)
                        if (urls.isEmpty()) {
                            failed++
                            continue
                        }
                        downloadRepository.enqueue(
                            DownloadTask(
                                id = UUID.randomUUID().toString(),
                                url = urls[0],
                                extraUrls = urls.drop(1),
                                fileName = file.name,
                                mimeType = guessMime(file.name),
                                totalBytes = file.size,
                                panKey = selectedPan.value,
                                fid = file.fid,
                                relativePath = discovered.relativePath,
                            )
                        )
                        ok++
                    } catch (_: Exception) {
                        failed++
                    }
                }
                val truncated = if (crawled.truncated) "（文件过多，仅前 ${FolderCrawler.MAX_FILES} 个）" else ""
                panel.update {
                    it.copy(
                        expandingFolder = null,
                        snackbar = "「${dir.name}」已加入 $ok 个下载" +
                            (if (failed > 0) "，$failed 个失败" else "") +
                            "$truncated——到下载页查看进度",
                    )
                }
            } catch (e: Exception) {
                panel.update {
                    it.copy(
                        expandingFolder = null,
                        snackbar = "展开文件夹失败：${e.message?.take(60)}",
                    )
                }
            }
        }
    }

    private fun guessMime(name: String): String = when {
        name.endsWith(".apk", true) -> "application/vnd.android.package-archive"
        name.endsWith(".mp4", true) -> "video/mp4"
        name.endsWith(".mkv", true) -> "video/x-matroska"
        name.endsWith(".mp3", true) -> "audio/mpeg"
        name.endsWith(".flac", true) -> "audio/flac"
        name.endsWith(".zip", true) -> "application/zip"
        name.endsWith(".rar", true) -> "application/x-rar-compressed"
        name.endsWith(".7z", true) -> "application/x-7z-compressed"
        name.endsWith(".bin", true) -> "application/octet-stream"
        else -> "application/octet-stream"
    }

    private companion object {
        /** 能力唯一来源在 PanCapabilities（domain 层），此处不再重复维护。 */

        /**
         * v0.18：初始直链条数（= 初始独立 CDN 节点数）。
         *
         * 直链数就是独立带宽源的数量——总吞吐 ≈ 节点数 × 单节点吞吐。
         * 过去只取 4 条，512 条连接全压 4 个节点（每节点 128 路严重过度
         * 订阅），单连接被摊到 7KB/s、总速卡在 1.1MB/s。取 8 条是
         * 「秒开 + 不撞 API 节流」的平衡点：更多节点由 worker 的节点扩容
         * 协程在下载过程中按 5s 节奏补齐（避免开局一次性打几十次 API）。
         */
        const val INITIAL_LINKS = 8
    }
}
