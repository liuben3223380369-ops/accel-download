package org.panboost.core.domain

/**
 * 并发自适应控制器（v7.6.0）——TCP Reno 的 AIMD 语义，纯 Kotlin 可单测。
 *
 * 为什么不是"用户选多少就一路开到多少"：
 *
 * 1. **提速**：旧实现慢启动固定 +1/块，从 16 爬到 512 要 496 个块完成，
 *    大文件前几十秒只有 16 条连接在跑。这里改成**时间驱动**（每
 *    [rampMs] 翻倍），16→512 约 1.5s 完成。
 * 2. **反风控**：CDN 侧的真实限制是"单 IP 并发连接数"，超了直接
 *    412/429。旧实现只在失败时腰斩一次，然后靠 +1 慢慢爬回去，
 *    很快又撞墙——反复撞墙本身就是风控画像里的"异常客户端"。
 *    这里用 ssthresh 记住撞墙位置，之后只在 ssthresh 以下做
 *    **加性增长**（每 [aiDivisor] 分之一），缓慢试探而不再冲锋。
 *
 * 状态机与 TCP 拥塞控制一致：
 * - SLOW_START：`limit` 指数增长，直到触到 `ssthresh`
 * - CONGESTION_AVOIDANCE：`limit` 加性增长，每 [aiDivisor] 次成功 +1/16
 * - 任何一次限流（429/412/503/挑战页）：`limit *= 3/4`，
 *   `ssthresh = limit`，退回 CONGESTION_AVOIDANCE
 *
 * 线程安全：所有字段由调用方（Worker 的协程）串行访问；`limit` 用
 * @Volatile 保证跨线程可见（worker 只读它做门控）。
 */
class Aimd(
    private val floor: Int = MIN_LIMIT,
    private val ceiling: Int = MAX_LIMIT,
    start: Int = DEFAULT_START,
    private val rampMs: Long = RAMP_INTERVAL_MS,
    private val aiDivisor: Int = AI_DIVISOR,
) {

    enum class Phase { SLOW_START, CONGESTION_AVOIDANCE }

    /** 当前并发上限（worker 只读）。 */
    @Volatile
    var limit: Int = start.coerceIn(floor, ceiling)
        private set

    /** 慢启动阈值：触到即转加性增长。 */
    var ssthresh: Int = ceiling
        private set

    var phase: Phase = Phase.SLOW_START
        private set

    /** 限流次数（日志/诊断用）。 */
    var throttledCount: Int = 0
        private set

    // 哨兵用 -1 而不是 0：单测会传 nowMs=0，用 0 当"未初始化"会
    // 每次 tick 都重新初始化，慢启动永远爬不上去
    private var lastRampAt = NOT_STARTED
    private var aiCredits = 0

    /**
     * 时间驱动爬升（由排队中的 worker 周期调用）。
     *
     * 一次最多补 4 个档位——长时间没有 worker 排队（说明已经跑满）
     * 时不该在恢复瞬间暴涨。
     */
    fun onTick(nowMs: Long): Int {
        if (phase != Phase.SLOW_START) return limit
        if (lastRampAt == NOT_STARTED) {
            lastRampAt = nowMs
            return limit
        }
        val elapsed = nowMs - lastRampAt
        if (elapsed < rampMs) return limit
        val steps = (elapsed / rampMs).coerceAtMost(MAX_CATCH_UP_STEPS).toInt()
        lastRampAt = nowMs
        var next = limit
        repeat(steps) {
            next = (next * 2).coerceAtMost(ssthresh)
        }
        limit = next.coerceIn(floor, ceiling)
        if (limit >= ssthresh) {
            phase = Phase.CONGESTION_AVOIDANCE
            aiCredits = 0
        }
        return limit
    }

    /** 一个块成功完成。 */
    fun onSuccess(): Int {
        if (phase == Phase.SLOW_START) {
            // 慢启动阶段由 onTick 驱动，成功不额外加速（避免并发翻倍叠加）
            return limit
        }
        aiCredits++
        if (aiCredits < aiDivisor) return limit
        aiCredits = 0
        // 加性增长：每次 +limit/16（至少 +1），上限 ceiling
        val step = (limit / 16).coerceAtLeast(1)
        limit = (limit + step).coerceAtMost(ceiling).coerceIn(floor, ceiling)
        return limit
    }

    /**
     * 撞上限流/风控：乘性回退到 3/4，并记住位置。
     *
     * 3/4 而不是 TCP 的 1/2：网盘 CDN 的并发限制通常是个软阈值，
     * 砍半会让吞吐直接腰斩且恢复很慢；3/4 只退一步就够绕开，
     * 连续撞墙才会继续退到 floor。
     */
    fun onThrottled(): Int {
        throttledCount++
        phase = Phase.CONGESTION_AVOIDANCE
        aiCredits = 0
        limit = (limit * DECREASE_NUM / DECREASE_DEN).coerceAtLeast(floor)
        ssthresh = limit
        return limit
    }

    /** 诊断串（日志用）。 */
    fun describe(): String =
        "limit=$limit ssthresh=$ssthresh ${if (phase == Phase.SLOW_START) "慢启动" else "加性"}" +
            if (throttledCount > 0) " 限流${throttledCount}次" else ""

    companion object {
        const val MIN_LIMIT = 4
        const val MAX_LIMIT = 1024
        const val DEFAULT_START = 16
        const val RAMP_INTERVAL_MS = 300L
        const val AI_DIVISOR = 16
        const val DECREASE_NUM = 3
        const val DECREASE_DEN = 4
        const val MAX_CATCH_UP_STEPS = 4L
        private const val NOT_STARTED = -1L
    }
}
