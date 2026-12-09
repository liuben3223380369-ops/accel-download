package org.panboost.core.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 分片内容自校验：一致性、损坏检测、缺记录放行、多块隔离、清理。 */
class PartDigestsTest {

    @Test
    fun `下载后装配内容一致则通过`() {
        val d = PartDigests()
        val data = "hello world".toByteArray()
        d.update(0, data, data.size)
        val hex = d.finish(0)
        assertTrue(hex != null)
        assertEquals(64, hex!!.length) // SHA-256 hex
        assertTrue(d.verify(0, data))
    }

    @Test
    fun `装配时内容被改动则校验失败`() {
        val d = PartDigests()
        val data = "original content".toByteArray()
        d.update(0, data, data.size)
        d.finish(0)
        val corrupted = "corrupted content".toByteArray()
        assertFalse(d.verify(0, corrupted))
    }

    @Test
    fun `没有校验记录的片直接放行`() {
        val d = PartDigests()
        assertTrue(d.verify(99, "anything".toByteArray()))
        assertFalse(d.has(99))
    }

    @Test
    fun `多片互不干扰`() {
        val d = PartDigests()
        val a = "block-a".toByteArray()
        val b = "block-b".toByteArray()
        d.update(0, a, a.size)
        d.update(1, b, b.size)
        d.finish(0)
        d.finish(1)
        assertTrue(d.verify(0, a))
        assertTrue(d.verify(1, b))
        assertFalse(d.verify(0, b))
    }

    @Test
    fun `finish后可重新更新同片（重试场景）`() {
        val d = PartDigests()
        val first = "first".toByteArray()
        d.update(0, first, first.size)
        d.finish(0)
        val second = "second".toByteArray()
        d.update(0, second, second.size)
        d.finish(0)
        assertTrue(d.verify(0, second))
        assertFalse(d.verify(0, first))
    }

    @Test
    fun `clear后所有记录清空`() {
        val d = PartDigests()
        val data = "x".toByteArray()
        d.update(0, data, data.size)
        d.finish(0)
        d.clear()
        assertFalse(d.has(0))
        assertTrue(d.verify(0, "different".toByteArray()))
    }

    @Test
    fun `finish后才建立校验记录`() {
        val d = PartDigests()
        val data = "x".toByteArray()
        d.update(0, data, data.size)
        assertFalse(d.has(0)) // 只 update 还没结算
        d.finish(0)
        assertTrue(d.has(0))
    }
}
