package org.panboost.core.domain

/**
 * 顺序落盘的"已提交偏移"控制块（v7.9.0）。
 *
 * 参考 N_m3u8DL-RE 的 `*.meta`（fsync 之后才写的已提交偏移）与
 * GeZi/SequentialFileStorage 的顺序落盘。解决的是合并阶段崩溃的问题：
 *
 * > 旧实现把 N 个 part 顺序拷进最终文件时若中断（进程被杀/断电），
 * > 目标文件处于半写状态，但没有任何权威信息说明"写到哪了"，
 * > 下次只能整份重下。
 *
 * 本类只做一件事：维护一个**单调不减的已提交字节偏移**。写入方按顺序
 * 追加数据，每完成一段并 fsync 成功后才调用 [commit] 推进偏移；控制块
 * 序列化到磁盘。崩溃后重新读回偏移，**只信任这段前缀**，其余视为未完成。
 *
 * 关键不变量（可单测）：
 * 1. 偏移只能前进，不能后退（防止乱序提交把已完成数据标回未完成）；
 * 2. 提交量不能超过文件总大小（防止写坏控制文件导致越界）；
 * 3. 序列化的偏移在崩溃恢复后原样读回。
 *
 * 纯 Kotlin，无 I/O，便于穷举边界。
 */
data class SequentialCommit(
    /** 文件总字节数（提交上限）。 */
    val total: Long,
    /** 已 fsync 并提交的字节数。 */
    val committed: Long = 0L,
) {

    init {
        require(total >= 0) { "total 不能为负" }
        require(committed in 0..total) { "committed 越界: $committed / $total" }
    }

    /**
     * 提交 [bytes] 字节，返回推进后的新对象。
     *
     * - bytes <= 0：无变化（不报错，容错重复提交）
     * - 超限：截断到 total（宁可少提交也不越界）
     */
    fun commit(bytes: Long): SequentialCommit {
        if (bytes <= 0) return this
        val next = minOf(committed + bytes, total)
        return if (next == committed) this else copy(committed = next)
    }

    /** 是否全部提交完成。 */
    fun isComplete(): Boolean = committed >= total

    /** 剩余未提交字节。 */
    fun remaining(): Long = total - committed

    /** 进度百分比（0-100，总大小为 0 时视为 100）。 */
    fun percent(): Int = if (total == 0L) 100 else (committed * 100 / total).toInt()

    fun serialize(): String = buildString {
        appendLine("panboost-sequential $VERSION")
        appendLine("total=$total")
        appendLine("committed=$committed")
    }

    companion object {
        const val VERSION = 1
        const val FILE_NAME = "sequential.commit"

        /** 解析控制块；任何异常/版本不符返回 null（调用方按"从头写"处理）。 */
        fun parse(text: String): SequentialCommit? {
            return try {
                val lines = text.lineSequence().filter { it.isNotBlank() }.toList()
                if (lines.size < 3) return null
                val header = lines[0].split(" ")
                if (header.size != 2 || header[0] != "panboost-sequential") return null
                if (header[1].toIntOrNull() != VERSION) return null
                val total = lines[1].removePrefix("total=").toLongOrNull() ?: return null
                val committed = lines[2].removePrefix("committed=").toLongOrNull() ?: return null
                if (committed !in 0..total) return null
                SequentialCommit(total, committed)
            } catch (_: Exception) {
                null
            }
        }
    }
}
