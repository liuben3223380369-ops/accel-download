package org.panboost.core.data

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 全局下载偏好（v0.15）。
 *
 * ## 解决什么
 *
 * 线程选择此前只作用于「粘贴直链下载」这一个入口——从网盘文件列表、
 * 整夹下载、分享解析点下载时，走的是 DownloadTask 的默认值 512，用户在
 * 下载页选的线程数**根本没传进去**；而且选择不持久化，杀进程后归位。
 *
 * 本类把「线程数 / 渐进加速 / 突破网盘限速保护」三项做成**全局偏好**，
 * 由 [DownloadRepositoryImpl] 在 enqueue/retry 时统一下发到所有下载入口，
 * UI 侧在切换时写回。这样无论从哪个入口发起下载，偏好都一致生效。
 */
@Singleton
class DownloadPrefs @Inject constructor(
    @ApplicationContext context: Context,
) {
    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** 线程选择：auto / 8 / 16 / ... / 1024。 */
    var threadsChoice: String
        get() = prefs.getString(KEY_THREADS, DEFAULT_THREADS) ?: DEFAULT_THREADS
        set(value) = prefs.edit().putString(KEY_THREADS, value).apply()

    /**
     * 渐进加速（v0.15）：true = 从少量连接起步、按时间翻倍爬到目标线程数
     * （TCP 慢启动语义）；false = 固定目标并发直接起跑。默认关闭，保持
     * 原有稳定行为，用户可按需开启。
     */
    var rampMode: Boolean
        get() = prefs.getBoolean(KEY_RAMP, false)
        set(value) = prefs.edit().putBoolean(KEY_RAMP, value).apply()

    /**
     * 突破网盘限速保护（v0.15）：true = 忽略 PanBudget 实测并发拐点，
     * 完全按用户选择的线程数开跑。警告：迅雷超 16 会大面积 503、UC 超
     * 256 每条摊薄到十几 KB，属于服务端硬约束，开启后风险自负。默认关闭。
     */
    var ignoreCap: Boolean
        get() = prefs.getBoolean(KEY_IGNORE_CAP, false)
        set(value) = prefs.edit().putBoolean(KEY_IGNORE_CAP, value).apply()

    private companion object {
        const val PREFS = "panboost_download_prefs"
        const val KEY_THREADS = "threads"
        const val KEY_RAMP = "ramp"
        const val KEY_IGNORE_CAP = "ignore_cap"
        const val DEFAULT_THREADS = "512"
    }
}
