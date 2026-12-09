package org.panboost.core.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * acw_sc__v2 挑战求解单测（v0.11——OpenList CalcAcwScV2 移植核验）。
 */
class AcwScV2Test {

    @Test
    fun `solve_returns40CharHex`() {
        val arg1 = "A1B2C3D4E5F6A7B8C9D0E1F2A3B4C5D6E7F8A9B0"
        val out = AcwScV2.solve(arg1)
        assertEquals(40, out.length)
        assertTrue(out.all { it in "0123456789abcdef" })
    }

    @Test
    fun `solve_isDeterministic`() {
        val arg1 = "1234567890ABCDEF1234567890ABCDEF12345678"
        assertEquals(AcwScV2.solve(arg1), AcwScV2.solve(arg1))
    }

    @Test
    fun `arg1Of_extractsFromChallengeHtml`() {
        val html = "<script>var _0x=['x'];var arg1='ACBDEF0123456789ACBDEF0123456789ACBDEF01';</script>"
        assertEquals("ACBDEF0123456789ACBDEF0123456789ACBDEF01", AcwScV2.arg1Of(html))
    }

    @Test
    fun `arg1Of_nullOnNormalPage`() {
        assertNull(AcwScV2.arg1Of("<html><body>normal lanzou page</body></html>"))
    }

    @Test
    fun `solve_matchesKnownVector`() {
        // 全 0 输入 → BOX 置换不变（同字符）→ 与掩码逐字节异或
        // → 结果即掩码自身的 hex 串
        val arg1 = "0000000000000000000000000000000000000000"
        val mask = "3000176000856006061501533003690027800375"
        assertEquals(mask, AcwScV2.solve(arg1))
    }

    @Test
    fun `solve_handlesShorterArg1`() {
        // 防御：arg1 长度异常时不越界（BOX 下标越界会被跳过）
        val out = AcwScV2.solve("ABCDEF1234")
        assertNotNull(out)
    }
}
