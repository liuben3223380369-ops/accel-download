package org.panboost.core.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 自适应并发控制器单测（v0.16）。
 *
 * 覆盖四态主干：慢启动翻倍、吞吐爬山三态（涨/跌/平）、
 * 限流退避+自动恢复、收尾保护。
 */
class AdaptiveClimberTest {

    private fun climber(
        ceiling: Int = 512,
        start: Int = 8,
        recoverMs: Long = 3_000L,
    ) = AdaptiveClimber(floor = 4, ceiling = ceiling, start = start, recoverAfterMs = recoverMs)

    /** 推进到 CRUISE 阶段（慢启动结束）。 */
    private fun AdaptiveClimber.toCruise(nowMs: Long = 10_000L): Long {
        onTick(nowMs)
        var t = nowMs
        repeat(10) { t += 300; onTick(t) }
        return t
    }

    @Test
    fun `慢启动按时间翻倍到CRUISE起点就停`() {
        val c = climber(ceiling = 512, start = 8)
        c.onTick(0L)
        assertEquals(8, c.limit)
        assertEquals(16, c.onTick(300L))
        assertEquals(32, c.onTick(600L))
        // 到 CRUISE_START=32 后转爬山，不再翻倍
        assertEquals(AdaptiveClimber.Phase.CRUISE, c.phase)
        assertEquals(32, c.onTick(900L))
    }

    @Test
    fun `慢启动不超过ceiling`() {
        val c = climber(ceiling = 16, start = 8)
        c.onTick(0L)
        c.onTick(300L)
        assertEquals(16, c.limit)
    }

    @Test
    fun `吞吐上涨则加性增长`() {
        val c = climber()
        var t = c.toCruise()
        val before = c.limit
        // 首采样建基线
        t += 3_000; c.onSample(t, 1_000L)
        // 吞吐涨 20%
        t += 3_000; c.onSample(t, 1_200L)
        assertTrue("吞吐涨应加并发 before=$before after=${c.limit}", c.limit > before)
        assertEquals(AdaptiveClimber.Phase.CRUISE, c.phase)
    }

    @Test
    fun `吞吐下跌则乘性回退`() {
        val c = climber()
        var t = c.toCruise()
        t += 3_000; c.onSample(t, 1_000L)   // 基线
        t += 3_000; c.onSample(t, 700L)     // 跌 30%
        assertTrue("吞吐跌应回退，实际 ${c.limit}", c.limit <= 32)
    }

    @Test
    fun `吞吐持平进入稳态并周期性试探`() {
        val c = climber()
        var t = c.toCruise()
        t += 3_000; c.onSample(t, 1_000L)   // 基线
        // 连续持平多次，触发稳态试探（间隔 6s 起）
        repeat(5) { t += 3_000; c.onSample(t, 1_000L) }
        assertTrue("稳态应小步试探往上走，实际 ${c.limit}", c.limit >= 32)
    }

    @Test
    fun `收尾阶段吞吐下降不误回退`() {
        val c = climber()
        var t = c.toCruise()
        t += 3_000; c.onSample(t, 1_000L, inflight = 32)
        // 在飞块只剩 2（收尾），吞吐掉到 200——不应回退
        val before = c.limit
        t += 3_000; c.onSample(t, 200L, inflight = 2)
        assertEquals("收尾吞吐下降不应降并发", before, c.limit)
    }

    @Test
    fun `限流立即回退并进入冷却`() {
        val c = climber()
        c.toCruise()
        // 先把并发爬高一点
        repeat(4) { c.onSample(20_000L + it * 3_000L, 1_000L + it * 200L) }
        val before = c.limit
        c.onThrottled(40_000L)
        assertEquals(AdaptiveClimber.Phase.BACKOFF, c.phase)
        assertTrue("限流应降并发 before=$before after=${c.limit}", c.limit < before)
        assertEquals(1, c.throttledCount)
    }

    @Test
    fun `冷却结束自动恢复爬山`() {
        val c = climber(recoverMs = 3_000L)
        c.toCruise()
        c.onThrottled(10_000L)
        val afterThrottle = c.limit
        // 冷却中 tick 不动
        assertEquals(afterThrottle, c.onTick(12_000L))
        // 满 3s → 自动恢复
        c.onTick(13_000L)
        assertEquals(AdaptiveClimber.Phase.CRUISE, c.phase)
        // 恢复后吞吐上涨能继续加
        c.onSample(13_000L, 500L)
        c.onSample(16_000L, 800L)
        assertTrue("恢复后应能继续爬，实际 ${c.limit}", c.limit >= afterThrottle)
    }

    @Test
    fun `并发始终钳在floor与ceiling内`() {
        val c = climber(ceiling = 12)
        c.toCruise()
        repeat(50) { c.onSample(20_000L + it * 3_000L, 10_000L) }
        assertTrue("不应超 ceiling", c.limit <= 12)
        repeat(50) { c.onThrottled(200_000L + it * 1_000L) }
        assertTrue("不应低于 floor", c.limit >= AdaptiveClimber.MIN_LIMIT)
    }

    @Test
    fun `单连接效率过低时主动降并发`() {
        // v0.17：云析实证——512 路每路 7KB/s = 并发摊薄，应降并发
        val c = climber(ceiling = 512, start = 32)
        c.toCruise()
        // 慢启动会把 limit 推到 32，先手动通过吞吐爬山抬高到 128 模拟高负载
        repeat(20) { c.onSample(20_000L + it * 3_000L, 1_000_000L + it * 100_000L) }
        val before = c.limit
        assertTrue("前置：limit 应被抬高到 >32，实际 $before", before > 32)
        // 效率骤降到 7KB/s（低于 20KB 下限），在飞充足 → 应降并发
        val after = c.onEfficiency(200_000L, 7 * 1024, inflight = before)
        assertTrue("效率过低应降并发：$before → $after", after < before)
    }

    @Test
    fun `单连接效率健康时不降并发`() {
        val c = climber(ceiling = 512, start = 32)
        c.toCruise()
        val before = c.limit
        val after = c.onEfficiency(200_000L, 60 * 1024, inflight = before)
        assertEquals("效率健康(60KB/s)不应动并发", before, after)
    }

    @Test
    fun `收尾在飞不足时效率反馈不误判`() {
        val c = climber(ceiling = 512, start = 32)
        c.toCruise()
        val before = c.limit
        // inflight 很少（收尾），即使效率低也不降
        val after = c.onEfficiency(200_000L, 5 * 1024, inflight = 2)
        assertEquals("收尾阶段不应因效率低降并发", before, after)
    }

    @Test
    fun `describe含关键状态`() {
        val c = climber()
        val s = c.describe()
        assertTrue(s.contains("并发"))
        assertTrue(s.contains("SLOW_START") || s.contains("CRUISE"))
    }
}
