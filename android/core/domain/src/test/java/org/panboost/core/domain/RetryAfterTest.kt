package org.panboost.core.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Retry-After 解析：数字秒、HTTP 日期、安全夹取、失败回退。 */
class RetryAfterTest {

    @Test
    fun `数字秒正确转换为毫秒`() {
        assertEquals(12_000L, RetryAfter.parse("12", 0L))
    }

    @Test
    fun `超出上限夹到MAX`() {
        assertEquals(RetryAfter.MAX_MS, RetryAfter.parse("99999", 0L))
    }

    @Test
    fun `过小的值夹到MIN`() {
        assertEquals(RetryAfter.MIN_MS, RetryAfter.parse("0", 0L))
    }

    @Test
    fun `无效头返回null`() {
        assertNull(RetryAfter.parse(null, 0L))
        assertNull(RetryAfter.parse("", 0L))
        assertNull(RetryAfter.parse("not-a-number", 0L))
    }

    @Test
    fun `HTTP日期形式解析`() {
        val now = 1_700_000_000_000L
        // 目标 = now + 8 秒
        val target = now + 8_000L
        val fmt = java.text.SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", java.util.Locale.US)
        fmt.timeZone = java.util.TimeZone.getTimeZone("GMT")
        val header = fmt.format(java.util.Date(target))
        assertEquals(8_000L, RetryAfter.parse(header, now))
    }

    @Test
    fun `HTTP日期已过期则夹到MIN`() {
        val now = 1_700_000_000_000L
        val fmt = java.text.SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", java.util.Locale.US)
        fmt.timeZone = java.util.TimeZone.getTimeZone("GMT")
        val header = fmt.format(java.util.Date(now - 60_000L))
        assertEquals(RetryAfter.MIN_MS, RetryAfter.parse(header, now))
    }

    @Test
    fun `resolve取服务端建议与本地退避较大者`() {
        // 服务端要求 12 秒，本地 2 秒 → 取 12 秒
        assertEquals(12_000L, RetryAfter.resolve("12", 2_000L, 0L))
        // 服务端只要 1 秒，本地 5 秒 → 取本地 5 秒
        assertEquals(5_000L, RetryAfter.resolve("1", 5_000L, 0L))
        // 无服务端建议 → 纯本地
        assertEquals(5_000L, RetryAfter.resolve(null, 5_000L, 0L))
    }
}
