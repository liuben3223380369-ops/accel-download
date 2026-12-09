package org.panboost.core.domain

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 整夹下载递归遍历：相对路径、子目录、上限、净化、异常。 */
class FolderCrawlerTest {

    private fun f(fid: String, name: String, dir: Boolean = false) =
        DriveFile(fid, name, 100L, dir, "")

    @Test
    fun `展开根目录与子目录 相对路径正确`() = runBlocking {
        val tree = mapOf(
            "root" to listOf(f("a", "视频.mp4"), f("d1", "剧集", true), f("d2", "空目录", true)),
            "d1" to listOf(f("b", "第1集.mp4"), f("d3", "花絮", true)),
            "d3" to listOf(f("c", "幕后.mp4")),
            "d2" to emptyList(),
        )
        val r = FolderCrawler.crawl("root") { tree[it] ?: emptyList() }
        assertFalse(r.truncated)
        assertEquals(null, r.error)
        val byRel = r.files.associateBy { it.relativePath }
        assertEquals("视频.mp4", byRel["视频.mp4"]?.file?.name)
        assertEquals("第1集.mp4", byRel["剧集/第1集.mp4"]?.file?.name)
        assertEquals("幕后.mp4", byRel["剧集/花絮/幕后.mp4"]?.file?.name)
        assertEquals(3, r.files.size)
    }

    @Test
    fun `文件数量上限生效并标记截断`() = runBlocking {
        val many = (1..(FolderCrawler.MAX_FILES + 5)).map { f("f$it", "file$it.bin") }
        val r = FolderCrawler.crawl("root") { if (it == "root") many else emptyList() }
        assertTrue(r.truncated)
        assertEquals(FolderCrawler.MAX_FILES, r.files.size)
    }

    @Test
    fun `超过最大深度标记截断`() = runBlocking {
        // 构造一条深链：每层一个目录一个文件
        val deep = FolderCrawler.MAX_DEPTH + 5
        val r = FolderCrawler.crawl("0") { fid ->
            val depth = fid.removePrefix("d").toIntOrNull() ?: 0
            if (depth >= deep) listOf(f("leaf", "leaf.bin"))
            else listOf(f("d${depth + 1}", "level${depth + 1}", true))
        }
        assertTrue(r.truncated)
    }

    @Test
    fun `列目录异常被捕获为 error`() = runBlocking {
        val r = FolderCrawler.crawl("root") { throw IllegalStateException("登录已过期") }
        assertEquals("登录已过期", r.error)
        assertTrue(r.files.isEmpty())
    }

    @Test
    fun `净化去掉非法字符与路径穿越段`() {
        assertEquals("a_b_c.mp4", FolderCrawler.sanitize("a:b*c.mp4"))
        assertEquals("正常/文件.mp4", FolderCrawler.sanitize("正常/./文件.mp4"))
        assertEquals("文件.mp4", FolderCrawler.sanitize("../文件.mp4"))
        assertEquals("x_y", FolderCrawler.sanitize("x?y"))
    }

    @Test
    fun `dirPart 正确取出目录部分`() {
        assertEquals("", FolderCrawler.dirPart(""))
        assertEquals("", FolderCrawler.dirPart("视频.mp4"))
        assertEquals("剧集", FolderCrawler.dirPart("剧集/第1集.mp4"))
        assertEquals("剧集/花絮", FolderCrawler.dirPart("剧集/花絮/幕后.mp4"))
    }

    @Test
    fun `五家网盘通用 遍历器只依赖listFiles lambda`() = runBlocking {
        // 模拟不同网盘返回相同结构，证明遍历器不挑网盘
        val uc = mapOf("root" to listOf(f("u", "uc文件.mp4")))
        val quark = mapOf("root" to listOf(f("q", "quark文件.mp4")))
        val rUc = FolderCrawler.crawl("root") { uc[it] ?: emptyList() }
        val rQuark = FolderCrawler.crawl("root") { quark[it] ?: emptyList() }
        assertEquals("uc文件.mp4", rUc.files.first().file.name)
        assertEquals("quark文件.mp4", rQuark.files.first().file.name)
    }
}
