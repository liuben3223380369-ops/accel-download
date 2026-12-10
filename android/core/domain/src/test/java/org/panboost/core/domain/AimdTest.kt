package org.panboost.core.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Aimd 并发控制器单测（v7.6.0）。
 *
 * 覆盖 TCP Reno 语义的四条主干：指数爬升、触阈转加性、
 * 限流乘性回退、下限保护。
 */
class AimdTest {

    private fun aimd(start: Int = 16, ceiling: Int = 1024) =
        Aimd(floor = 4, ceiling = ceiling, start = start, rampMs = 300L, aiDivisor = 4)

    @Test
    fun `初始值即起点`() {
        assertEquals(16, aimd().limit)
        assertEquals(Aimd.Phase.SLOW_START, aimd().phase)
    }

    @Test
    fun `首次 tick 只记录时间点不爬升`() {
        val a = aimd()
        assertEquals(16, a.onTick(1_000L))
        assertEquals(16, a.limit)
    }

    @Test
    fun `慢启动按时间翻倍`() {
        val a = aimd()
        a.onTick(0L)
        assertEquals(32, a.onTick(300L))
        assertEquals(64, a.onTick(600L))
        assertEquals(128, a.onTick(900L))
    }

    @Test
    fun `单次 tick 最多补四档`() {
        val a = aimd()
        a.onTick(0L)
        // 停了 100 秒，也只允许翻 4 次：16 -> 256
        assertEquals(256, a.onTick(100_000L))
    }

    @Test
    fun `爬升不超过 ssthresh 且触阈后转加性`() {
        val a = aimd()
        a.onTick(0L)
        a.onThrottled() // limit=12, ssthresh=12, 转 CONGESTION_AVOIDANCE
        assertEquals(12, a.limit)
        assertEquals(Aimd.Phase.CONGESTION_AVOIDANCE, a.phase)
        // 加性阶段 tick 不再爬升
        assertEquals(12, a.onTick(10_000L))
        assertEquals(12, a.limit)
    }

    @Test
    fun `加性增长每次至少加一`() {
        val a = aimd()
        a.onTick(0L)
        a.onThrottled() // limit 12, aiDivisor=4
        repeat(4) { a.onSuccess() }
        assertEquals(13, a.limit) // 12 + max(12/16,1) = 13
        repeat(4) { a.onSuccess() }
        assertEquals(14, a.limit)
    }

    @Test
    fun `慢启动阶段的成功不额外加速`() {
        val a = aimd()
        repeat(10) { a.onSuccess() }
        assertEquals(16, a.limit)
    }

    @Test
    fun `限流乘性回退四分之三`() {
        val a = aimd(start = 512)
        assertEquals(384, a.onThrottled())
        assertEquals(288, a.onThrottled())
        assertEquals(216, a.onThrottled())
        assertEquals(3, a.throttledCount)
    }

    @Test
    fun `连续限流不会跌破下限`() {
        val a = aimd(start = 16)
        repeat(20) { a.onThrottled() }
        assertEquals(4, a.limit)
        assertTrue(a.limit >= 4)
    }

    @Test
    fun `加性增长不会超过天花板`() {
        val a = aimd(start = 8, ceiling = 10)
        // 先转加性
        a.onTick(0L)
        a.onThrottled() // limit=6 ssthresh=6
        repeat(200) { a.onSuccess() }
        assertTrue("limit=${a.limit} 应 <= 10", a.limit <= 10)
    }

    @Test
    fun `限流后重新慢启动到 ssthresh 为止`() {
        val a = aimd(start = 64)
        a.onTick(0L)
        a.onThrottled() // limit=48, ssthresh=48
        assertEquals(48, a.limit)
        // 已是加性阶段，tick 不动
        assertEquals(48, a.onTick(100_000L))
    }

    @Test
    fun `describe 含关键状态`() {
        val a = aimd()
        val s = a.describe()
        assertTrue(s.contains("limit=16"))
        assertTrue(s.contains("慢启动"))
    }

    @Test
    fun `渐进模式撞限流后能恢复爬回目标`() {
        // v0.15：渐进模式（recoverAfterMs>0）撞墙回退后，安静够久应重新
        // 慢启动并把 ssthresh 抬回 ceiling，从而爬回用户选的目标值——
        // 修复旧 AIMD"撞一次就永久回不去"的缺陷。
        val a = Aimd(floor = 4, ceiling = 512, start = 8, recoverAfterMs = 3_000L)
        a.onTick(0L)
        // 爬到较高位后撞墙
        repeat(6) { a.onTick((it + 1) * 300L) }
        assertTrue("撞墙前应已爬升，实际 ${a.limit}", a.limit >= 64)
        a.onThrottled(2_000L) // limit *= 3/4，进加性，记时刻
        val afterThrottle = a.limit
        // 加性阶段 tick 不动
        assertEquals(afterThrottle, a.onTick(4_000L))
        // 安静满 3s（now - 2000 >= 3000）→ 重新慢启动
        a.onTick(5_000L)
        assertEquals(Aimd.Phase.SLOW_START, a.phase)
        // 继续 tick 应重新翻倍往上爬（能回到目标方向）
        val before = a.limit
        val climbed = a.onTick(5_300L)
        assertTrue("恢复后应重新爬升 before=$before after=$climbed", climbed > before)
    }

    @Test
    fun `渐进模式未到恢复时间不爬升`() {
        val a = Aimd(floor = 4, ceiling = 512, start = 8, recoverAfterMs = 3_000L)
        a.onTick(0L)
        repeat(6) { a.onTick((it + 1) * 300L) }
        a.onThrottled(2_000L)
        val after = a.limit
        // 只过了 1s，未到 3s 恢复窗口，仍在加性、tick 不爬
        assertEquals(after, a.onTick(3_000L))
        assertEquals(Aimd.Phase.CONGESTION_AVOIDANCE, a.phase)
    }

    @Test
    fun `云析模式 floor等于ceiling时撞限流并发不下降`() {
        // v8.1.0：Worker 以 floor=ceiling=用户选择值构造 Aimd（云析模式）。
        // 这锁定了"撞限流不吞吞吐"的不变量——防止以后又改回压到个位数导致 258KB/s。
        val a = Aimd(floor = 32, ceiling = 32, start = 32)
        repeat(20) { a.onThrottled() }
        assertEquals(32, a.limit)
        repeat(100) { a.onSuccess() }
        assertEquals(32, a.limit)
    }
}
