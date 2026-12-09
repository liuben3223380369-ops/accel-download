package org.panboost.core.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * acw_sc__v2 会话单测（v0.12——答案进程级共享 + 作废语义）。
 */
class AcwSessionTest {

    private val logs = mutableListOf<Pair<String, String>>()
    private val log = object : RiskLog {
        override fun info(msg: String) { logs += "INFO" to msg }
        override fun warn(msg: String) { logs += "WARN" to msg }
        override fun error(msg: String) { logs += "ERROR" to msg }
    }

    @Test
    fun `初始无答案`() {
        val s = AcwSession(log)
        assertFalse(s.has())
        assertEquals("", s.current())
    }

    @Test
    fun `update后缓存答案并可复用`() {
        val s = AcwSession(log)
        val arg1 = "A1B2C3D4E5F6A7B8C9D0E1F2A3B4C5D6E7F8A9B0"
        s.update(arg1)
        assertTrue(s.has())
        assertEquals(AcwScV2.solve(arg1), s.current())
    }

    @Test
    fun `新一轮挑战覆盖旧答案`() {
        val s = AcwSession(log)
        s.update("1111111111111111111111111111111111111111")
        val first = s.current()
        s.update("0000000000000000000000000000000000000000")
        assertEquals("3000176000856006061501533003690027800375", s.current())
        assertTrue(first != s.current())
    }

    @Test
    fun `invalidate清空并写WARN`() {
        val s = AcwSession(log)
        s.update("0000000000000000000000000000000000000000")
        s.invalidate()
        assertFalse(s.has())
        assertEquals("", s.current())
        assertTrue(logs.any { it.first == "WARN" && it.second.contains("作废") })
    }

    @Test
    fun `空状态下invalidate不写日志`() {
        val s = AcwSession(log)
        s.invalidate()
        assertTrue(logs.isEmpty())
    }
}
