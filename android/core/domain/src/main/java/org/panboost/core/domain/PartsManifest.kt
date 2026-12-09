package org.panboost.core.domain

/**
 * 分片续传控制文件（v7.8.0）。
 *
 * 对应 aria2 的 `.aria2` 控制文件（version + infoHash + pieceLength +
 * totalLength + bitfield）、N_m3u8DL-RE 的 `*.meta`、okdownload 的
 * `BreakpointInfo`。三者解决的是同一个问题：
 *
 * > 崩溃/失败/进程被杀之后，磁盘上那一堆分片还能不能用？
 *
 * panboost 此前只靠"part 文件长度"隐式记录进度，这有两个漏洞：
 *
 * 1. **块计划变了就全废**：块大小 = total / (threads × 8)，用户改了
 *    线程数再重试，part3 的边界已经和上次不是同一个区间，拼起来就是
 *    错位的文件——旧代码只校验"总大小对不对"，大小对但内容错位是
 *    查不出来的。
 * 2. **换了文件也照拼**：同一个任务 id 重跑时如果 fid 指向的文件变了
 *    （网盘里被替换/重新上传），旧分片会和新数据拼在一起。
 *
 * 所以控制文件只做一件事：**记录"这批分片属于哪一次下载"**，
 * 不一致就整目录丢弃。纯 Kotlin，可单测。
 */
data class PartsManifest(
    val version: Int = VERSION,
    /** 文件总字节数。 */
    val total: Long,
    /** 块大小（决定 part 索引 → 字节区间的映射）。 */
    val block: Long,
    /** 块数。 */
    val nblocks: Int,
    /**
     * 内容身份指纹。
     *
     * 由 网盘 key + fid + 文件名 + 总大小 拼成：这四项任意一项变化，
     * 旧分片都不能再用。刻意不用直链 URL——直链每次刷新都变，
     * 用它当身份等于永远无法续传。
     */
    val identity: String,
) {

    fun serialize(): String = buildString {
        appendLine("panboost-parts $version")
        appendLine("total=$total")
        appendLine("block=$block")
        appendLine("nblocks=$nblocks")
        appendLine("identity=$identity")
    }

    /**
     * 判定：磁盘上的旧控制文件（可能没有）与本次下载计划是否兼容。
     */
    fun verdictOn(existing: PartsManifest?): Verdict {
        if (existing == null) return Verdict.FRESH
        if (existing.version != version) return Verdict.DISCARD
        // 身份不同 = 不是同一个文件（或被重新上传过）
        if (existing.identity != identity) return Verdict.DISCARD
        // 总大小不同 = 服务端对象变了，或上次的探测是错的
        if (existing.total != total) return Verdict.DISCARD
        // 块计划不同 = part 索引的字节边界变了，逐块续传会拼出错位文件
        if (existing.block != block || existing.nblocks != nblocks) return Verdict.DISCARD
        return Verdict.RESUME
    }

    /** 已下载字节的粗估（按整块计，末块按实际长度）。 */
    fun estimateDoneBytes(partLengths: List<Long>): Long {
        var sum = 0L
        for (i in 0 until nblocks) {
            val want = expectedBlockBytes(i)
            val have = partLengths.getOrElse(i) { 0L }
            sum += have.coerceAtMost(want)
        }
        return sum
    }

    /** 第 i 块应有的字节数（末块可能短）。 */
    fun expectedBlockBytes(i: Int): Long {
        val start = i.toLong() * block
        return (minOf(start + block, total) - start).coerceAtLeast(0)
    }

    /** 完整块数（用于"可续传 N 块"的日志）。 */
    fun completeBlocks(partLengths: List<Long>): Int {
        var n = 0
        for (i in 0 until nblocks) {
            if (partLengths.getOrElse(i) { 0L } == expectedBlockBytes(i)) n++
        }
        return n
    }

    enum class Verdict {
        /** 没有旧控制文件：全新下载。 */
        FRESH,

        /** 兼容：可以从已有分片继续。 */
        RESUME,

        /** 不兼容：整目录丢弃，从头下载。 */
        DISCARD,
    }

    companion object {
        const val VERSION = 1

        /** 控制文件名（放在分片目录内）。 */
        const val FILE_NAME = "manifest.txt"

        /**
         * 解析控制文件。任何异常/缺字段都返回 null（当作没有控制文件），
         * 绝不让一个坏文件把任务卡死。
         */
        fun parse(text: String): PartsManifest? {
            val lines = text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
            if (lines.isEmpty()) return null
            val header = lines.first().split(" ")
            if (header.size != 2 || header[0] != "panboost-parts") return null
            val version = header[1].toIntOrNull() ?: return null
            val kv = HashMap<String, String>()
            for (line in lines.drop(1)) {
                val i = line.indexOf('=')
                if (i > 0) kv[line.substring(0, i)] = line.substring(i + 1)
            }
            return PartsManifest(
                version = version,
                total = kv["total"]?.toLongOrNull() ?: return null,
                block = kv["block"]?.toLongOrNull() ?: return null,
                nblocks = kv["nblocks"]?.toIntOrNull() ?: return null,
                identity = kv["identity"] ?: return null,
            )
        }
    }
}
