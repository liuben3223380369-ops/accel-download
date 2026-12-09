package org.panboost.core.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 每网盘连接预算：只夹有实测依据的网盘，没测过的原样放行。
 */
class PanBudgetTest {

    @Test
    fun `有实测数据的网盘返回实测拐点`() {
        assertEquals(512, PanBudget.forPan("quark"))
        assertEquals(256, PanBudget.forPan("uc"))
        assertEquals(64, PanBudget.forPan("alipan"))
        assertEquals(16, PanBudget.forPan("xunlei"))
    }

    @Test
    fun `没测过的网盘不设限`() {
        assertEquals(PanBudget.UNMEASURED, PanBudget.forPan("baidu"))
        assertEquals(PanBudget.UNMEASURED, PanBudget.forPan("lanzou"))
        assertEquals(PanBudget.UNMEASURED, PanBudget.forPan(null))
        assertEquals(PanBudget.UNMEASURED, PanBudget.forPan(""))
        assertEquals(PanBudget.UNMEASURED, PanBudget.forPan("   "))
    }

    @Test
    fun `key 大小写与空白容错`() {
        assertEquals(256, PanBudget.forPan(" UC "))
        assertEquals(16, PanBudget.forPan("XunLei"))
    }

    @Test
    fun `迅雷 512 被夹到 16——不是变慢，是超了直接 503`() {
        assertEquals(16, PanBudget.clamp("xunlei", 512))
        assertTrue(PanBudget.wasClamped("xunlei", 512))
    }

    @Test
    fun `夸克 512 不夹`() {
        assertEquals(512, PanBudget.clamp("quark", 512))
        assertFalse(PanBudget.wasClamped("quark", 512))
    }

    @Test
    fun `用户选得比拐点低时尊重用户`() {
        assertEquals(32, PanBudget.clamp("uc", 32))
        assertEquals(8, PanBudget.clamp("xunlei", 8))
    }

    @Test
    fun `未收录的网盘原样放行 1024`() {
        assertEquals(1024, PanBudget.clamp("baidu", 1024))
        assertFalse(PanBudget.wasClamped("baidu", 1024))
    }

    @Test
    fun `非法线程数至少为 1`() {
        assertEquals(1, PanBudget.clamp("quark", 0))
        assertEquals(1, PanBudget.clamp("quark", -5))
    }

    @Test
    fun `单任务软上限不超过平均份额的两倍`() {
        // 夸克 512，4 个任务同时跑 → 每份 128，软上限 256
        assertEquals(256, PanBudget.softCap("quark", 4))
        // 只剩 1 个任务 → 软上限就是预算本身
        assertEquals(512, PanBudget.softCap("quark", 1))
    }

    @Test
    fun `软上限永远不超过预算`() {
        assertEquals(16, PanBudget.softCap("xunlei", 1))
        assertEquals(16, PanBudget.softCap("xunlei", 0))
    }

    @Test
    fun `未收录网盘的软上限不限制`() {
        assertEquals(Int.MAX_VALUE, PanBudget.softCap("baidu", 8))
    }
}
