package org.panboost.core.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 慢连接抢占判定：阈值、年龄、冷却、剩余量、收尾放宽、每轮/每片上限。
 */
class ChunkPreemptorTest {

    private val now = 1_000_000L

    private fun sample(
        key: String,
        received: Long = 0,
        size: Long = 10L * 1024 * 1024,
        ageMs: Long = 30_000,
        lastBps: Long = 60L * 1024,
        preemptCount: Int = 0,
        lastPreemptAtMs: Long = 0L,
    ) = InflightSample(key, received, size, ageMs, lastBps, preemptCount, lastPreemptAtMs)

    @Test
    fun `全部连接都快时一个都不抢`() {
        val s = listOf(
            sample("a", lastBps = 60 * 1024),
            sample("b", lastBps = 55 * 1024),
            sample("c", lastBps = 50 * 1024),
            sample("d", lastBps = 45 * 1024),
        )
        assertTrue(ChunkPreemptor.select(s, avgPerConnBps = 55 * 1024, nowMs = now).isEmpty())
    }

    @Test
    fun `明显落后的一路被挑出`() {
        val s = listOf(
            sample("fast1", lastBps = 70 * 1024),
            sample("slow", lastBps = 5 * 1024),
            sample("fast2", lastBps = 65 * 1024),
            sample("fast3", lastBps = 60 * 1024),
        )
        val picked = ChunkPreemptor.select(s, avgPerConnBps = 60 * 1024, nowMs = now)
        assertEquals(listOf("slow"), picked)
    }

    @Test
    fun `刚建连的分片不抢（避开慢启动爬坡期）`() {
        val s = listOf(
            sample("young", lastBps = 1 * 1024, ageMs = 3_000),
            sample("f1", lastBps = 70 * 1024),
            sample("f2", lastBps = 70 * 1024),
            sample("f3", lastBps = 70 * 1024),
        )
        // 4 路 > ENDGAME_INFLIGHT，走常规门槛 MIN_AGE_MS=15s
        assertTrue(ChunkPreemptor.select(s, avgPerConnBps = 60 * 1024, nowMs = now).isEmpty())
    }

    @Test
    fun `冷却期内不重复抢同一片`() {
        val s = listOf(
            sample("cooling", lastBps = 1 * 1024, preemptCount = 1, lastPreemptAtMs = now - 3_000),
            sample("f1", lastBps = 70 * 1024),
            sample("f2", lastBps = 70 * 1024),
            sample("f3", lastBps = 70 * 1024),
        )
        assertTrue(ChunkPreemptor.select(s, avgPerConnBps = 60 * 1024, nowMs = now).isEmpty())
    }

    @Test
    fun `冷却期过了可以再抢`() {
        val s = listOf(
            sample("cooling", lastBps = 1 * 1024, preemptCount = 1, lastPreemptAtMs = now - 11_000),
            sample("f1", lastBps = 70 * 1024),
            sample("f2", lastBps = 70 * 1024),
            sample("f3", lastBps = 70 * 1024),
        )
        assertEquals(listOf("cooling"), ChunkPreemptor.select(s, avgPerConnBps = 60 * 1024, nowMs = now))
    }

    @Test
    fun `剩余不足 128KB 时不折腾（常规阶段）`() {
        val s = listOf(
            sample("almost", lastBps = 1 * 1024, received = 10L * 1024 * 1024 - 64 * 1024),
            sample("f1", lastBps = 70 * 1024),
            sample("f2", lastBps = 70 * 1024),
            sample("f3", lastBps = 70 * 1024),
        )
        assertTrue(ChunkPreemptor.select(s, avgPerConnBps = 60 * 1024, nowMs = now).isEmpty())
    }

    @Test
    fun `收尾阶段放宽剩余门槛——这正是 99% 卡住的场景`() {
        // 只剩 2 路在飞：一路已快下完且慢，一路正常
        val s = listOf(
            sample("tail", lastBps = 4 * 1024, received = 10L * 1024 * 1024 - 64 * 1024, ageMs = 5_000),
            sample("f1", lastBps = 70 * 1024),
        )
        assertEquals(listOf("tail"), ChunkPreemptor.select(s, avgPerConnBps = 60 * 1024, nowMs = now))
    }

    @Test
    fun `收尾阶段仍然避开刚建连的分片`() {
        val s = listOf(
            sample("tail", lastBps = 1 * 1024, ageMs = 1_000),
            sample("f1", lastBps = 70 * 1024),
        )
        assertTrue(ChunkPreemptor.select(s, avgPerConnBps = 60 * 1024, nowMs = now).isEmpty())
    }

    @Test
    fun `单分片最多抢 3 次`() {
        val s = listOf(
            sample("hopeless", lastBps = 1 * 1024, preemptCount = ChunkPreemptor.MAX_PER_CHUNK),
            sample("f1", lastBps = 70 * 1024),
            sample("f2", lastBps = 70 * 1024),
            sample("f3", lastBps = 70 * 1024),
        )
        assertTrue(ChunkPreemptor.select(s, avgPerConnBps = 60 * 1024, nowMs = now).isEmpty())
    }

    @Test
    fun `每轮最多抢 2 路，且优先最慢的`() {
        val s = listOf(
            sample("worst", lastBps = 1 * 1024),
            sample("bad", lastBps = 2 * 1024),
            sample("meh", lastBps = 3 * 1024),
            sample("ok1", lastBps = 70 * 1024),
            sample("ok2", lastBps = 70 * 1024),
        )
        val picked = ChunkPreemptor.select(s, avgPerConnBps = 60 * 1024, nowMs = now)
        assertEquals(listOf("worst", "bad"), picked)
    }

    @Test
    fun `阈值随平均单连接速度上浮——快的网盘不放过 80KB 的连接`() {
        // 平均 200KB/s → 阈值 100KB/s
        assertEquals(100L * 1024, ChunkPreemptor.threshold(200L * 1024))
        val s = listOf(
            sample("eighty", lastBps = 80 * 1024),
            sample("f1", lastBps = 220 * 1024),
            sample("f2", lastBps = 210 * 1024),
            sample("f3", lastBps = 200 * 1024),
        )
        assertEquals(listOf("eighty"), ChunkPreemptor.select(s, avgPerConnBps = 200L * 1024, nowMs = now))
    }

    @Test
    fun `绝对下限兜住平均值被拉低的退化`() {
        // 全都很慢（平均 10KB/s）→ 阈值取绝对下限 12KB/s
        assertEquals(ChunkPreemptor.MIN_BPS, ChunkPreemptor.threshold(10L * 1024))
        // 11KB/s 低于 12KB/s，仍算慢；此时全部慢说明是整站限速，最多抢 2 路不炸
        val s = listOf(
            sample("a", lastBps = 11 * 1024),
            sample("b", lastBps = 11 * 1024),
            sample("c", lastBps = 11 * 1024),
            sample("d", lastBps = 11 * 1024),
        )
        assertEquals(2, ChunkPreemptor.select(s, avgPerConnBps = 10L * 1024, nowMs = now).size)
    }

    @Test
    fun `全局都慢时不抢占避免重连风暴`() {
        // v0.17：512 路每路 7KB/s（avg 低于绝对下限 12KB），非收尾阶段
        // 全被判慢——此时抢占只会重连风暴，必须整体跳过。
        val s = (0 until 12).map { sample("c$it", lastBps = 7 * 1024) }
        assertEquals(
            "高并发(12路)+全局慢(avg=7KB<12KB)不应抢任何片",
            0,
            ChunkPreemptor.select(s, avgPerConnBps = 7 * 1024, nowMs = now).size,
        )
    }

    @Test
    fun `收尾阶段全局慢仍抢占`() {
        // 只剩 2 路在磨（endgame），即使平均低也要重连去救"99%卡住"
        val s = listOf(
            sample("a", lastBps = 7 * 1024),
            sample("b", lastBps = 6 * 1024),
        )
        val picked = ChunkPreemptor.select(s, avgPerConnBps = 6 * 1024, nowMs = now)
        assertTrue("收尾仍应抢占（两路都慢，最多抢 MAX_PER_TICK 路）", picked.isNotEmpty())
    }

    @Test
    fun `空列表不炸`() {
        assertTrue(ChunkPreemptor.select(emptyList(), 0, now).isEmpty())
    }

    @Test
    fun `remaining 不为负`() {
        val s = sample("over", received = 20L * 1024 * 1024)
        assertEquals(0L, s.remaining)
    }
}
