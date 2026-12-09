package org.panboost.core.data

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 跨任务并发记忆（v7.6.0）。
 *
 * ## 解决什么
 *
 * 每次新建下载任务都从默认档起步，意味着**每次都重新撞一次 CDN 的
 * 并发墙**：512 条连接打过去 → 412/429 → 退避 → 再爬 → 再撞。
 * 对同一个网盘、同一个账号、同一段时间，这个墙的位置基本不变。
 * 反复撞墙在风控侧就是"异常客户端"的典型画像。
 *
 * 记住上次"跑完且没被限流"的并发上限，下次直接从这里起步：
 * - 学到的值 < 用户选择 → 用学到的值起步（AIMD 会自己往上试）
 * - 学到的值 ≥ 用户选择 → 用用户选择（用户主权）
 *
 * ## 为什么只记"未被限流"的值
 *
 * 记撞墙后的值会让并发**单调下滑**（每次任务都从更低的点起步，
 * 永远回不去）。只有"全程没触发限流"才更新，等于记住的是
 * **已验证安全的上界**。
 */
@Singleton
class ConcurrencyMemory @Inject constructor(
    @ApplicationContext context: Context,
) {

    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /**
     * 本次任务该从多少并发起步。
     *
     * @param panKey  网盘 key（空串表示直链下载，按 "direct" 归类）
     * @param requested 用户选择/auto 探针给出的值
     */
    fun startFor(panKey: String, requested: Int): Int {
        val learned = learnedFor(panKey)
        if (learned <= 0) return requested
        return minOf(requested, learned)
    }

    /** 上次学到的安全并发（0 = 无记录）。 */
    fun learnedFor(panKey: String): Int =
        prefs.getInt(key(panKey), 0)

    /**
     * 记录本次结果。
     *
     * @param throttled 本次是否触发过限流（429/412/挑战页）
     * @param limit 任务结束时的并发上限
     */
    fun record(panKey: String, limit: Int, throttled: Boolean) {
        if (limit <= 0) return
        if (throttled) {
            // 撞过墙：把已知安全上界下调到本次最终值（只降不升）
            val prev = learnedFor(panKey)
            if (prev == 0 || limit < prev) {
                prefs.edit().putInt(key(panKey), limit).apply()
            }
            return
        }
        // 全程未限流：这是已验证的安全上界，记下来（只升不降）
        val prev = learnedFor(panKey)
        if (limit > prev) {
            prefs.edit().putInt(key(panKey), limit).apply()
        }
    }

    private fun key(panKey: String) = "cc:${panKey.ifBlank { "direct" }}"

    private companion object {
        const val PREFS = "panboost_concurrency"
    }
}
