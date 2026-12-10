package org.panboost.core.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 节点扩容策略单测（v0.18）。
 *
 * 核心命题：**并行度的瓶颈是 CDN 节点数，不是连接数**。
 * 直链数 = 独立带宽源数量，总吞吐 ≈ N × 单节点吞吐。
 */
class NodeScalingPolicyTest {

    @Test
    fun `目标节点数按每节点32路摊分并发上限`() {
        // 512 并发 → 16 节点（每节点 32 路，云析实证的健康区）
        assertEquals(16, NodeScalingPolicy.targetNodes(512))
        // 1024 并发 → 32 节点（正好是节点上限）
        assertEquals(32, NodeScalingPolicy.targetNodes(1024))
        // 32 并发 → 1 节点
        assertEquals(1, NodeScalingPolicy.targetNodes(32))
        // 64 并发 → 2 节点
        assertEquals(2, NodeScalingPolicy.targetNodes(64))
    }

    @Test
    fun `目标节点数向上取整且钳在上限内`() {
        // 33 并发 → 2 节点（向上取整）
        assertEquals(2, NodeScalingPolicy.targetNodes(33))
        // 4096 并发 → 钳到 32（MAX_NODES）
        assertEquals(32, NodeScalingPolicy.targetNodes(4096))
        // 0/负数 → 至少 1
        assertEquals(1, NodeScalingPolicy.targetNodes(0))
        assertEquals(1, NodeScalingPolicy.targetNodes(-5))
    }

    @Test
    fun `首次扩容立即放行`() {
        val plan = NodeScalingPolicy.planExpansion(
            currentNodes = 4,
            targetNodes = 16,
            lastExpandAt = Long.MIN_VALUE,
            nowMs = 1_000_000L,
            expandable = true,
        )
        assertTrue("首次扩容应立即放行", plan > 0)
        assertTrue("单批不超过 EXPAND_BATCH", plan <= NodeScalingPolicy.EXPAND_BATCH)
    }

    @Test
    fun `扩容节奏未到间隔不扩`() {
        val last = 1_000_000L
        val now = last + NodeScalingPolicy.EXPAND_INTERVAL_MS - 1
        val plan = NodeScalingPolicy.planExpansion(
            currentNodes = 4,
            targetNodes = 16,
            lastExpandAt = last,
            nowMs = now,
            expandable = true,
        )
        assertEquals("间隔未到不应扩链（防 API 连发撞风控）", 0, plan)
    }

    @Test
    fun `扩容节奏到点放行`() {
        val last = 1_000_000L
        val now = last + NodeScalingPolicy.EXPAND_INTERVAL_MS
        val plan = NodeScalingPolicy.planExpansion(
            currentNodes = 4,
            targetNodes = 16,
            lastExpandAt = last,
            nowMs = now,
            expandable = true,
        )
        assertTrue("间隔已到应放行", plan > 0)
    }

    @Test
    fun `已达目标节点数不再扩`() {
        val plan = NodeScalingPolicy.planExpansion(
            currentNodes = 16,
            targetNodes = 16,
            lastExpandAt = Long.MIN_VALUE,
            nowMs = 1_000_000L,
            expandable = true,
        )
        assertEquals("已达目标不应再扩", 0, plan)
    }

    @Test
    fun `不支持多节点的网盘不扩`() {
        val plan = NodeScalingPolicy.planExpansion(
            currentNodes = 1,
            targetNodes = 16,
            lastExpandAt = Long.MIN_VALUE,
            nowMs = 1_000_000L,
            expandable = false,
        )
        assertEquals("不可扩展时返回 0", 0, plan)
    }

    @Test
    fun `扩容批量不超过批次上限且不超过缺口`() {
        // 缺口 2 → 只补 2
        assertEquals(
            2,
            NodeScalingPolicy.planExpansion(2, 4, Long.MIN_VALUE, 0L, true),
        )
        // 缺口 100 → 只补一批
        assertEquals(
            NodeScalingPolicy.EXPAND_BATCH,
            NodeScalingPolicy.planExpansion(2, 102, Long.MIN_VALUE, 0L, true),
        )
    }

    @Test
    fun `仅夸克和UC支持多节点`() {
        assertTrue(NodeScalingPolicy.supportsMultiNode("quark"))
        assertTrue(NodeScalingPolicy.supportsMultiNode("uc"))
        assertTrue(NodeScalingPolicy.supportsMultiNode("QUARK"))
        assertFalse(NodeScalingPolicy.supportsMultiNode("baidu"))
        assertFalse(NodeScalingPolicy.supportsMultiNode("alipan"))
        assertFalse(NodeScalingPolicy.supportsMultiNode("lanzou"))
        assertFalse(NodeScalingPolicy.supportsMultiNode("xunlei"))
        assertFalse(NodeScalingPolicy.supportsMultiNode(null))
    }

    @Test
    fun `每节点连接数按节点数均摊`() {
        // 512 并发摊到 16 节点 → 每节点 32 路
        assertEquals(32, NodeScalingPolicy.connectionsPerNode(512, 16))
        // 512 并发摊到 4 节点 → 每节点 128 路（v0.16 的过度订阅状态）
        assertEquals(128, NodeScalingPolicy.connectionsPerNode(512, 4))
        // 节点数为 0 不炸
        assertTrue(NodeScalingPolicy.connectionsPerNode(512, 0) > 0)
    }
}
