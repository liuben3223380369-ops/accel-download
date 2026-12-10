package org.panboost.core.domain

import kotlin.math.max
import kotlin.math.min

/**
 * 自适应并发控制器（v0.16）——**吞吐反馈爬山**，纯 Kotlin 可单测。
 *
 * ## 为什么替掉 Aimd
 *
 * Aimd 是 TCP 拥塞控制的直接移植：它只在**撞限流**（429/412/503）时才
 * 降并发，靠"加性增长"盲目往上顶。问题有二：
 * 1. 它不知道"带宽天花板在哪"——吞吐已经不再增长了还在一个劲加连接，
 *    多出来的连接纯属开销（TLS/内存/被 CDN 记异常特征）。
 * 2. 它把"降并发"和"限流"绑死——吞吐因慢链/网络抖动塌下来时，
 *    它毫无感知，用户看到的就是"速度掉了但连接数没变"。
 *
 * AdaptiveClimber 把**实测吞吐**作为主反馈信号：
 * - **慢启动**：时间驱动翻倍，几十毫秒内从起步值爬到探测起点（复用经验证的时间驱动思路）；
 * - **爬山**：每个采样周期比较总吞吐——
 *   - 吞吐显著上升 → 加性增长（继续加连接还有收益）；
 *   - 吞吐显著下降 → 乘性回退（可能撞软阈值或带宽饱和，退一步）；
 *   - 吞吐持平 → 进入稳态，周期性小步试探（探天花板是否上移）；
 * - **限流**：任何 429/412/503/挑战页 → 立即乘性回退并进入冷却，
 *   冷却结束自动恢复爬山（不会永久停在低位）。
 *
 * ## 健壮性设计
 * - 吞吐变化用**相对比例**（跨网盘快慢自适应，不依赖绝对带宽经验值）；
 * - 稳态试探步长随时间**指数退避拉长**（避免反复试探撞墙形成风控画像）；
 * - 所有调整都钳在 [floor, ceiling] 内；
 * - 单线程串行访问（worker 内部），`limit` 用 @Volatile 跨线程可见。
 */
class AdaptiveClimber(
    private val floor: Int = MIN_LIMIT,
    private val ceiling: Int = MAX_LIMIT,
    start: Int = DEFAULT_START,
    private val rampMs: Long = RAMP_MS,
    private val recoverAfterMs: Long = RECOVER_MS,
) {
    enum class Phase { SLOW_START, CRUISE, BACKOFF }

    /** 当前并发上限（worker 只读，用于门控）。 */
    @Volatile
    var limit: Int = start.coerceIn(floor, ceiling)
        private set

    var phase: Phase = Phase.SLOW_START
        private set

    /** 限流次数（日志/诊断用）。 */
    var throttledCount: Int = 0
        private set

    /** 观测到的峰值吞吐（B/s），诊断用。 */
    @Volatile
    var peakBps: Long = 0L
        private set

    private var lastRampAt = NOT_STARTED
    private var lastSampleAt = NOT_STARTED
    private var lastBps = 0L
    private var lastThrottleAt = NOT_STARTED
    /** 稳态试探间隔：连续试探无收益就指数拉长。 */
    private var probeIntervalMs = MIN_PROBE_INTERVAL_MS
    private var lastProbeAt = NOT_STARTED
    /** v0.17：单连接效率检查时刻。 */
    private var lastEffCheckAt = NOT_STARTED

    /**
     * 时间驱动慢启动（排队中的 worker 周期调用）。
     * 每 [rampMs] 翻倍，一次调用最多补 [MAX_CATCH_UP_STEPS] 档，
     * 到 [CRUISE_START] 后转入爬山阶段——不让慢启动直接冲到天花板。
     */
    fun onTick(nowMs: Long): Int {
        if (phase != Phase.SLOW_START) {
            // 退避冷却结束 → 自动恢复爬山（健壮性核心：不会卡在低位）
            if (phase == Phase.BACKOFF && lastThrottleAt != NOT_STARTED &&
                nowMs - lastThrottleAt >= recoverAfterMs) {
                phase = Phase.CRUISE
                lastBps = 0L              // 重置吞吐基线，重新校准
                probeIntervalMs = MIN_PROBE_INTERVAL_MS
                lastProbeAt = NOT_STARTED
            }
            return limit
        }
        if (lastRampAt == NOT_STARTED) {
            lastRampAt = nowMs
            return limit
        }
        val elapsed = nowMs - lastRampAt
        if (elapsed < rampMs) return limit
        val steps = (elapsed / rampMs).coerceAtMost(MAX_CATCH_UP_STEPS).toInt()
        lastRampAt = nowMs
        repeat(steps) {
            limit = (limit * 2).coerceAtMost(minOf(ceiling, CRUISE_START))
        }
        if (limit >= minOf(ceiling, CRUISE_START)) {
            phase = Phase.CRUISE
            lastBps = 0L
        }
        return limit
    }

    /**
     * 吞吐采样反馈（看门狗每 [SAMPLE_INTERVAL_MS] 调一次，传**总吞吐** B/s）。
     *
     * @param totalBps 本采样周期的总吞吐（所有在飞块增量 / 周期）。
     * @param inflight 在飞块数；过少时说明进入收尾，吞吐下降不是并发的锅，不据此回退。
     */
    fun onSample(nowMs: Long, totalBps: Long, inflight: Int = Int.MAX_VALUE): Int {
        if (totalBps > peakBps) peakBps = totalBps
        if (phase != Phase.CRUISE) return limit
        // 收尾保护：在飞块很少时吞吐必然下降（没活干），不能误判为并发过高
        if (inflight < maxOf(floor, limit / 4)) return limit
        if (lastSampleAt == NOT_STARTED) {
            lastSampleAt = nowMs
            lastBps = totalBps
            return limit
        }
        if (nowMs - lastSampleAt < SAMPLE_INTERVAL_MS) return limit
        lastSampleAt = nowMs
        if (lastBps <= 0) {
            lastBps = totalBps
            return limit
        }
        val change = (totalBps - lastBps).toDouble() / lastBps
        lastBps = totalBps

        when {
            // 吞吐涨：加性增长（还有收益，继续加）
            change >= GAIN_RATIO -> {
                val step = maxOf(1, limit / CLIMB_DIVISOR)
                limit = (limit + step).coerceIn(floor, ceiling)
                probeIntervalMs = MIN_PROBE_INTERVAL_MS   // 有收益，试探节奏归位
                lastProbeAt = NOT_STARTED
            }

            // 吞吐跌：乘性回退（撞软阈值/带宽饱和，退一步止血）
            change <= DROP_RATIO -> {
                limit = (limit * DROP_NUM / DROP_DEN).coerceIn(floor, ceiling)
                probeIntervalMs = MIN_PROBE_INTERVAL_MS
                lastProbeAt = NOT_STARTED
            }

            // 持平：稳态，周期性小步试探天花板是否上移
            else -> {
                if (lastProbeAt == NOT_STARTED) lastProbeAt = nowMs
                if (nowMs - lastProbeAt >= probeIntervalMs) {
                    lastProbeAt = nowMs
                    limit = (limit + 1).coerceIn(floor, ceiling)
                    // 连续试探无收益 → 间隔翻倍（最多 MAX_PROBE_INTERVAL_MS）
                    probeIntervalMs = (probeIntervalMs * 2).coerceAtMost(MAX_PROBE_INTERVAL_MS)
                }
            }
        }
        return limit
    }

    /**
     * v0.17：单连接效率反馈（云析实证的补充闭环）。
     *
     * 当"平均单连接速度"长期低于 [EFFICIENCY_FLOOR_BPS]，说明并发已经高到
     * 把带宽摊薄（云析日志：512 路每路 7KB/s）——此时该降并发，而不是靠
     * 抢占去掐断重连（那会形成重连风暴）。反之效率健康则不动。
     *
     * 只在 CRUISE 阶段生效；[inflight] 过少（收尾）时跳过，避免误判。
     * @param avgPerConnBps 本周期平均单连接速度（字节/秒）
     * @return 调整后的并发上限
     */
    fun onEfficiency(nowMs: Long, avgPerConnBps: Long, inflight: Int): Int {
        if (phase != Phase.CRUISE) return limit
        if (inflight < maxOf(floor, limit / 2)) return limit  // 收尾/在飞不足，不判
        if (nowMs - lastEffCheckAt < EFFICIENCY_CHECK_MS) return limit
        lastEffCheckAt = nowMs
        if (avgPerConnBps > 0 && avgPerConnBps < EFFICIENCY_FLOOR_BPS) {
            // 效率过低 = 并发摊薄，降一档让每路吃回 bandwidth
            limit = (limit * EFFICIENCY_NUM / EFFICIENCY_DEN).coerceIn(floor, ceiling)
            lastBps = 0L  // 重置吞吐基线，让下一次 onSample 重新校准
        }
        return limit
    }

    /**
     * 撞限流（429/412/503/挑战页）：立即乘性回退并进入冷却。
     * [nowMs] 为 -1 时不记冷却时刻（兼容旧调用）。
     */
    fun onThrottled(nowMs: Long): Int {
        throttledCount++
        phase = Phase.BACKOFF
        limit = (limit * BACKOFF_NUM / BACKOFF_DEN).coerceIn(floor, ceiling)
        lastThrottleAt = nowMs
        return limit
    }

    /** 诊断串（日志用）。 */
    fun describe(): String =
        "并发$limit/$ceiling ${phase.name} 峰值${peakBps / 1024}KB/s" +
            if (throttledCount > 0) " 限流${throttledCount}次" else ""

    companion object {
        const val MIN_LIMIT = 4
        const val MAX_LIMIT = 1024
        const val DEFAULT_START = 8
        /** 慢启动爬到此值即转爬山（不一次冲满）。 */
        const val CRUISE_START = 32
        const val RAMP_MS = 300L
        /** 限流后冷却 3s 自动恢复。 */
        const val RECOVER_MS = 3_000L
        /** 吞吐采样周期（看门狗 TICK 5s，这里允许更快）。 */
        const val SAMPLE_INTERVAL_MS = 3_000L

        /** 吞吐涨 ≥8% 判为有收益。 */
        const val GAIN_RATIO = 0.08
        /** 吞吐跌 ≥15% 判为需回退（留滞回带，避免抖动）。 */
        const val DROP_RATIO = -0.15
        const val CLIMB_DIVISOR = 8
        const val DROP_NUM = 4
        const val DROP_DEN = 5
        const val BACKOFF_NUM = 2
        const val BACKOFF_DEN = 3

        const val MIN_PROBE_INTERVAL_MS = 6_000L
        const val MAX_PROBE_INTERVAL_MS = 60_000L
        const val MAX_CATCH_UP_STEPS = 4L

        /** v0.17：单连接效率下限——低于此值(云析实测正常 40~80KB/s)判为并发摊薄。 */
        const val EFFICIENCY_FLOOR_BPS = 20L * 1024
        /** 效率检查周期（每 5s 一次，与看门狗同频）。 */
        const val EFFICIENCY_CHECK_MS = 5_000L
        /** 效率过低时的降幅：×0.75，温和收敛避免震荡。 */
        const val EFFICIENCY_NUM = 3
        const val EFFICIENCY_DEN = 4

        private const val NOT_STARTED = -1L
    }
}
