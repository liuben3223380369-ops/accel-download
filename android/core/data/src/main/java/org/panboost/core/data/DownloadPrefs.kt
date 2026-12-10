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
 * 本类把「线程数并发上限」做成**全局偏好**，由 [DownloadRepositoryImpl]
 * 在 enqueue/retry 时统一下发到所有下载入口，UI 侧在切换时写回。
 * 这样无论从哪个入口发起下载，偏好都一致生效。
 *
 * v0.16：并发具体值不再固定——AdaptiveClimber 在此上限内按实测吞吐
 * 自动爬山找最优。手动的「渐进加速/突破保护」开关已移除。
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

    private companion object {
        const val PREFS = "panboost_download_prefs"
        const val KEY_THREADS = "threads"
        const val DEFAULT_THREADS = "512"
    }
}
