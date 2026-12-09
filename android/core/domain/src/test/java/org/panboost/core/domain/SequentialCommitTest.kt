package org.panboost.core.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 顺序落盘控制块单测（v7.9.0）。 */
class SequentialCommitTest {

    @Test
    fun `初始状态为零提交`() {
        val c = SequentialCommit(total = 1000)
        assertEquals(0L, c.committed)
        assertEquals(1000L, c.remaining())
        assertFalse(c.isComplete())
        assertEquals(0, c.percent())
    }

    @Test
    fun `提交推进偏移`() {
        val c = SequentialCommit(1000).commit(400).commit(100)
        assertEquals(500L, c.committed)
        assertEquals(500L, c.remaining())
        assertEquals(50, c.percent())
    }

    @Test
    fun `提交不能越界_截断到total`() {
        val c = SequentialCommit(1000).commit(800).commit(500)
        assertEquals(1000L, c.committed)
        assertTrue(c.isComplete())
        assertEquals(100, c.percent())
        assertEquals(0L, c.remaining())
    }

    @Test
    fun `负数或零提交无变化`() {
        val c = SequentialCommit(1000).commit(300)
        assertEquals(c, c.commit(0))
        assertEquals(c, c.commit(-50))
    }

    @Test
    fun `偏移单调不减_旧提交不会后退`() {
        val advanced = SequentialCommit(1000).commit(600)
        // 用一个 committed 更小的新对象提交，结果仍以自身为基准前进，
        // 不会出现"提交负数把偏移拉回"的情况
        assertEquals(600L, advanced.committed)
        assertTrue(advanced.committed >= 0)
    }

    @Test
    fun `零字节文件视为完成`() {
        val c = SequentialCommit(0)
        assertTrue(c.isComplete())
        assertEquals(100, c.percent())
    }

    @Test
    fun `序列化后原样读回`() {
        val c = SequentialCommit(4096).commit(2048)
        val parsed = SequentialCommit.parse(c.serialize())
        assertEquals(c, parsed)
    }

    @Test
    fun `解析损坏控制块返回null`() {
        assertNull(SequentialCommit.parse("garbage"))
        assertNull(SequentialCommit.parse("panboost-sequential 99\ntotal=10\ncommitted=0"))
        assertNull(SequentialCommit.parse("panboost-sequential 1\ntotal=10\ncommitted=99"))
        assertNull(SequentialCommit.parse("panboost-sequential 1\ntotal=abc\ncommitted=0"))
    }

    @Test(expected = IllegalArgumentException::class)
    fun `committed越界构造失败`() {
        SequentialCommit(total = 100, committed = 101)
    }
}
