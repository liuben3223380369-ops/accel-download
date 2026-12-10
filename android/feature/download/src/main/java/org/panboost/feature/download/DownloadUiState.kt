package org.panboost.feature.download

import org.panboost.core.domain.DownloadStatus
import org.panboost.core.domain.DownloadTask

/**
 * 下载屏单一 UiState（第 3 周 MVI）。
 *
 * 不可变 data class：ViewModel 内 stateIn 派生，UI collectAsState
 * 渲染——任何变化都经新 List 传播（Composable 逐项 diff）。
 * activeCount 供"开始下载"按钮的防重复文案（第 3 周验收：
 * 无重复排队）。
 */
data class DownloadUiState(
    val tasks: List<DownloadTask> = emptyList(),
    val urlInput: String = "",
    /** 线程选择（v5.1.0：auto/8~1024，默认 512；v0.15 全局生效）。 */
    val threadsChoice: String = "512",
    /** v0.15：渐进加速（少量起步→翻倍爬到目标线程数）。 */
    val rampMode: Boolean = false,
    /** v0.15：突破网盘限速保护（忽略实测并发拐点，风险自负）。 */
    val ignoreCap: Boolean = false,
) {
    val activeCount: Int
        get() = tasks.count {
            it.status == DownloadStatus.QUEUED || it.status == DownloadStatus.RUNNING
        }

    val hasTasks: Boolean
        get() = tasks.isNotEmpty()
}

/** 意图（v5.0.0 扩展：URL 直链下载）。 */
sealed interface DownloadIntent {
    data object StartMockDownload : DownloadIntent
    data object StartUrlDownload : DownloadIntent
    data class UrlChanged(val url: String) : DownloadIntent

    /** 线程选择切换（v5.1.0）。 */
    data class ThreadsChanged(val choice: String) : DownloadIntent
    /** v0.15：渐进加速开关。 */
    data class RampChanged(val enabled: Boolean) : DownloadIntent
    /** v0.15：突破网盘限速保护开关。 */
    data class IgnoreCapChanged(val enabled: Boolean) : DownloadIntent
    data class Cancel(val taskId: String) : DownloadIntent
    data class Retry(val taskId: String) : DownloadIntent
}
