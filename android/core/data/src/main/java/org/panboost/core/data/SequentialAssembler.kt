package org.panboost.core.data

import org.panboost.core.domain.SequentialCommit
import java.io.File

/**
 * v7.9.0：顺序落盘装配器的控制块（状态持久化层）。
 *
 * 配合 [MediaStoreDownloadsWriter.SeekableOutput] 实现"边下边写最终文件、
 * 免合并、峰值磁盘 1×"。本类只管**状态**，实际按 offset 写入由
 * SeekableOutput.writeAt 完成。
 *
 * 控制块内容（分片目录内 `sequential.commit`）：
 * ```
 * panboost-sequential 1
 * total=1000
 * committed=400
 * uri=content://media/external/downloads/123
 * ```
 *
 * 崩溃恢复语义：
 * - committed 是**已 fsync 的字节前缀**——只信任这段，其余重下；
 * - uri 是上次的 MediaStore 条目，恢复时复用同一个文件句柄，
 *   避免"新建空文件从头写"；
 * - total 不符（换文件/服务端对象变了）→ 整块状态作废，从头开始。
 */
class SequentialAssembler(
    private val partsDir: File,
    private val total: Long,
) {
    private val commitFile = File(partsDir, SequentialCommit.FILE_NAME)

    /** 控制块记录：提交偏移 + 目标 uri。 */
    data class State(val commit: SequentialCommit, val uri: String?)

    /** 读取状态；不存在/损坏/版本不符/总大小不符 → 全新状态。 */
    fun current(): State {
        if (!commitFile.exists()) return State(SequentialCommit(total), null)
        val text = try {
            commitFile.readText()
        } catch (_: Exception) {
            return State(SequentialCommit(total), null)
        }
        // 复用领域层的解析（校 header/version/committed∈[0,total]），
        // 再单独校验 total 一致 + 取出 uri
        val commit = SequentialCommit.parse(text) ?: return State(SequentialCommit(total), null)
        if (commit.total != total) return State(SequentialCommit(total), null)
        val uri = text.lineSequence()
            .firstOrNull { it.startsWith("uri=") }
            ?.removePrefix("uri=")
            ?.takeIf { it.isNotBlank() }
        return State(commit, uri)
    }

    /**
     * 持久化状态（原子替换）。**只在 output.sync() 成功后调用**——
     * 保证控制块记录的偏移一定是真正落盘的字节，崩溃后信任它是安全的。
     */
    fun persist(commit: SequentialCommit, uri: String?) {
        val text = buildString {
            append(commit.serialize())
            if (!uri.isNullOrBlank()) appendLine("uri=$uri")
        }
        val tmp = File(partsDir, "${SequentialCommit.FILE_NAME}.tmp")
        tmp.writeText(text)
        if (!tmp.renameTo(commitFile)) {
            commitFile.writeText(text)
            tmp.delete()
        }
    }

    /** 全新下载时清空旧控制块。 */
    fun reset() {
        if (commitFile.exists()) commitFile.delete()
    }

    /**
     * 判定块区间 [start, endExclusive) 是否已提交（在 committed 前缀内）。
     * 已提交则跳过——这是崩溃恢复"只信任前缀"的直接体现。
     */
    fun isCommitted(start: Long, endExclusive: Long, commit: SequentialCommit): Boolean =
        endExclusive <= commit.committed
}
