package org.panboost.core.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 控制文件单测（v7.8.0）。
 *
 * 重点覆盖两个"看起来能续传、实际会拼出错位文件"的场景：
 * 块计划变化、文件被替换。
 */
class PartsManifestTest {

    private val base = PartsManifest(
        total = 1000L,
        block = 100L,
        nblocks = 10,
        identity = "quark|fid123|a.bin|1000",
    )

    @Test
    fun `无控制文件判为全新`() {
        assertEquals(PartsManifest.Verdict.FRESH, base.verdictOn(null))
    }

    @Test
    fun `完全一致才允许续传`() {
        val restored = PartsManifest.parse(base.serialize())!!
        assertEquals(PartsManifest.Verdict.RESUME, base.verdictOn(restored))
    }

    @Test
    fun `线程数变化导致块计划变化必须丢弃`() {
        // 用户上次 512 线程（block=100），这次改成 16 线程（block=3200）
        val changed = base.copy(block = 3200L, nblocks = 1)
        assertEquals(PartsManifest.Verdict.DISCARD, base.verdictOn(changed))
    }

    @Test
    fun `文件被替换必须丢弃`() {
        val other = base.copy(identity = "quark|fid999|b.bin|1000")
        assertEquals(PartsManifest.Verdict.DISCARD, base.verdictOn(other))
    }

    @Test
    fun `总大小变化必须丢弃`() {
        assertEquals(PartsManifest.Verdict.DISCARD, base.verdictOn(base.copy(total = 2000L)))
    }

    @Test
    fun `版本不同必须丢弃`() {
        assertEquals(
            PartsManifest.Verdict.DISCARD,
            base.verdictOn(base.copy(version = PartsManifest.VERSION + 1)),
        )
    }

    @Test
    fun `序列化往返保真`() {
        val text = base.serialize()
        assertTrue(text.startsWith("panboost-parts 1"))
        val parsed = PartsManifest.parse(text)!!
        assertEquals(base.total, parsed.total)
        assertEquals(base.block, parsed.block)
        assertEquals(base.nblocks, parsed.nblocks)
        assertEquals(base.identity, parsed.identity)
    }

    @Test
    fun `身份里含等号或竖线也能解析`() {
        val weird = base.copy(identity = "quark|fid=1|x=y.bin|1000")
        val parsed = PartsManifest.parse(weird.serialize())!!
        assertEquals("quark|fid=1|x=y.bin|1000", parsed.identity)
    }

    @Test
    fun `坏文件一律返回 null 不抛异常`() {
        assertNull(PartsManifest.parse(""))
        assertNull(PartsManifest.parse("garbage"))
        assertNull(PartsManifest.parse("panboost-parts x\ntotal=1"))
        assertNull(PartsManifest.parse("panboost-parts 1\ntotal=abc\nblock=1\nnblocks=1\nidentity=x"))
        assertNull(PartsManifest.parse("panboost-parts 1\ntotal=1\nblock=1\nnblocks=1"))
    }

    @Test
    fun `末块长度按实际裁剪`() {
        // total=950, block=100 → 10 块，末块 50
        val m = base.copy(total = 950L)
        assertEquals(100L, m.expectedBlockBytes(0))
        assertEquals(50L, m.expectedBlockBytes(9))
    }

    @Test
    fun `已下字节按整块累加且不超过块长`() {
        val lengths = listOf(100L, 100L, 40L, 0L)
        // 前两块满、第三块 40，其余缺省
        assertEquals(240L, base.estimateDoneBytes(lengths))
    }

    @Test
    fun `超长分片不计入已下字节`() {
        // 旧版本写坏的超长 part 不能算作"已完成"
        assertEquals(100L, base.estimateDoneBytes(listOf(9999L)))
    }

    @Test
    fun `完整块计数只认精确匹配`() {
        val lengths = listOf(100L, 100L, 99L, 100L)
        assertEquals(3, base.completeBlocks(lengths))
    }
}
