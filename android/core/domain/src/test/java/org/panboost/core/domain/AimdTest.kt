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
