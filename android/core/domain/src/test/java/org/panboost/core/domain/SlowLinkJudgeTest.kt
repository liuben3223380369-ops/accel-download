package org.panboost.core.domain

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 慢链判定：核心是「高并发下单块摊薄属正常，不得误杀」。 */
class SlowLinkJudgeTest {

    @Test
    fun `UC 256并发 单块30KB 属正常 不判慢`() {
        // UC 7MB/s ÷ 每链128块 ≈ 55KB/s 公平份额；30KB/s 单块虽低，
        // 但真实链在 Azure/移动出口会波动——按 0.4 比例，阈值 22KB/s，
        // 30KB 不应误杀。这正是真机日志里被旧 64KB 阈值错杀的场景。
        val bw = SlowLinkJudge.chainBandwidthBps("uc")
        assertFalse(SlowLinkJudge.isSlow(30L * 1024, bw, 128))
    }

    @Test
    fun `UC 日志实况 48KB和33KB 都不判慢`() {
        val bw = SlowLinkJudge.chainBandwidthBps("uc")
        assertFalse(SlowLinkJudge.isSlow(48L * 1024, bw, 128))
        assertFalse(SlowLinkJudge.isSlow(33L * 1024, bw, 128))
    }

    @Test
    fun `明显低于公平份额才判慢`() {
        val bw = 7L * 1024 * 1024
        // 公平份额 7MB/128≈56KB，阈值≈22KB；5KB 远低于 → 判慢
        assertTrue(SlowLinkJudge.isSlow(5L * 1024, bw, 128))
    }

    @Test
    fun `低并发时绝对下限仍生效`() {
        // 8 并发下公平份额 896KB，阈值会很高，但真正 10KB 的块仍判慢
        assertTrue(SlowLinkJudge.isSlow(10L * 1024, 7L * 1024 * 1024, 8))
    }

    @Test
    fun `未测网盘带宽为零 交给绝对下限 不误杀正常块`() {
        // 未测网盘返回 0，公平份额退化为 FLOOR，30KB 正常块不判慢
        val bw = SlowLinkJudge.chainBandwidthBps("unknown-pan")
        assertTrue(bw == 0L)
        assertFalse(SlowLinkJudge.isSlow(30L * 1024, bw, 128))
    }

    @Test
    fun `零吞吐判慢`() {
        assertTrue(SlowLinkJudge.isSlow(0L, 7L * 1024 * 1024, 128))
    }

    @Test
    fun `夸克带宽档位正确`() {
        assertTrue(SlowLinkJudge.chainBandwidthBps("quark") == 20L * 1024 * 1024)
        assertTrue(SlowLinkJudge.chainBandwidthBps("ALIPAN") == 2_600L * 1024)
    }

    // ---- v0.9 相对判据（真机日志 #47 夸克 4 链全误杀场景） ----

    @Test
    fun `相对判据 大家都40KB 谁都不杀`() {
        // 日志 #47 实锤场景：4 链×128 块，单块 29~49KB/s 全是健康摊薄
        val others = List(16) { 40L * 1024 }
        assertFalse(SlowLinkJudge.isSlowRelative(49L * 1024, others))
        assertFalse(SlowLinkJudge.isSlowRelative(29L * 1024, others))
    }

    @Test
    fun `相对判据 显著低于同伴中位 判慢`() {
        val others = List(16) { 40L * 1024 }
        // 7KB/s vs 中位 40KB/s（35% 阈值 = 14KB/s）→ 真慢链
        assertTrue(SlowLinkJudge.isSlowRelative(7L * 1024, others))
    }

    @Test
    fun `相对判据 样本不足 宁可不杀`() {
        assertFalse(SlowLinkJudge.isSlowRelative(1L, List(3) { 40L * 1024 }))
    }

    @Test
    fun `相对判据 零吞吐直接杀`() {
        val others = List(16) { 40L * 1024 }
        assertTrue(SlowLinkJudge.isSlowRelative(0L, others))
    }

    @Test
    fun `相对判据 排除本链样本后自校准`() {
        // 本链全是 7KB/s 的样本不进 others（Worker 侧按链排除）——
        // 这里验证：只有其他链样本参与中位数
        val others = listOf(40L * 1024, 40L * 1024, 40L * 1024, 42L * 1024, 38L * 1024)
        assertFalse(SlowLinkJudge.isSlowRelative(38L * 1024, others))
        assertTrue(SlowLinkJudge.isSlowRelative(10L * 1024, others))
    }
}
