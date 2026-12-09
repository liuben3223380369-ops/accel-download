package org.panboost.core.logging

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 统一应用日志（v5.0.0：v3.2.8 applog.py 的原生等价物）。
 *
 * 三大诊断体系对齐旧版：
 * - crash-*.txt    CrashReporter（v4.1.1 已有）
 * - app-YYYYMMDD.log 本模块——关键操作流水，按天轮转保留 7 天
 * - 内存环形缓冲 RING_MAX=500 条——「日志」屏实时可见
 *
 * 设计约束（旧版同款）：
 * - 线程安全（synchronized）——Worker 并发写安全
 * - 文件写失败静默降级（只进内存 ring）——日志绝不弄崩 App
 */
@Singleton
class AppLog @Inject constructor(
    @ApplicationContext private val context: Context,
) {

    data class Entry(val time: Long, val level: String, val tag: String, val msg: String)

    private val ring = ArrayDeque<Entry>(RING_MAX)
    private val dayFmt = SimpleDateFormat("yyyyMMdd", Locale.US)
    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.US)
    private val dir: File? = run {
        try {
            File(context.getExternalFilesDir(null) ?: context.filesDir, "logs").apply {
                mkdirs()
            }
        } catch (_: Exception) {
            null
        }
    }

    fun info(tag: String, msg: String) = write("INFO", tag, msg)
    fun warn(tag: String, msg: String) = write("WARN", tag, msg)
    fun error(tag: String, msg: String) = write("ERROR", tag, msg)

    /** 环形缓冲快照（日志屏消费；旧→新顺序）。 */
    fun snapshot(): List<Entry> = synchronized(ring) { ring.toList() }

    /**
     * v0.6：全量导出（日志屏「导出」按钮 → 系统分享面板）。
     *
     * Android 11+ 受限存储下用户无法用文件管理器进入
     * Android/data/ 取日志——导出走 ACTION_SEND 纯文本，
     * 不需要 FileProvider / 存储权限。
     *
     * 来源：按天落盘文件（完整）→ 为空时退回内存环（500 条）。
     * 尾部截断 1MB：排查问题只关心最近的行为。
     */
    fun exportText(): String {
        val sb = StringBuilder("盘加速日志导出 ${timeFmt.format(Date())} ${dayFmt.format(Date())}\n")
        try {
            val d = dir
            if (d != null) {
                d.listFiles { f -> f.name.startsWith("app-") }
                    ?.sortedBy { it.name }
                    ?.forEach { f ->
                        sb.append("==== ").append(f.name).append(" ====\n").append(f.readText())
                    }
            }
        } catch (_: Exception) {
        }
        if (sb.length <= HEADER_LEN) {
            // 无落盘文件（仅内存模式）——退回环形缓冲
            sb.append("==== 内存环（最近 $RING_MAX 条） ====\n")
            synchronized(ring) {
                for (e in ring) {
                    sb.append(timeFmt.format(Date(e.time))).append(' ')
                        .append(e.level).append(" [").append(e.tag).append("] ")
                        .append(e.msg).append('\n')
                }
            }
        }
        return if (sb.length > EXPORT_MAX) {
            "……（前段截断，只保留最近 1MB）\n" + sb.substring(sb.length - EXPORT_MAX)
        } else {
            sb.toString()
        }
    }

    /**
     * v0.7：导出为 TXT 文件到系统下载目录（日志屏「存 TXT」）。
     *
     * Android 10+：MediaStore.Downloads 写入——无需任何存储权限；
     * Android 9-：写公共 Download 目录（调用方需已请求
     * WRITE_EXTERNAL_STORAGE 运行时权限）。
     * 返回人类可读的位置描述；失败返回 null。
     */
    fun exportToFile(): String? {
        val text = exportText()
        val name = "panboost-log-" +
                SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date()) + ".txt"
        return try {
            if (android.os.Build.VERSION.SDK_INT >= 29) {
                val values = android.content.ContentValues().apply {
                    put(android.provider.MediaStore.Downloads.DISPLAY_NAME, name)
                    put(android.provider.MediaStore.Downloads.MIME_TYPE, "text/plain")
                }
                val uri = context.contentResolver.insert(
                    android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    values,
                ) ?: return null
                context.contentResolver.openOutputStream(uri)?.use {
                    it.write(text.toByteArray(Charsets.UTF_8))
                } ?: return null
                "下载（系统下载目录）/$name"
            } else {
                val dir = android.os.Environment
                    .getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOWNLOADS)
                val f = java.io.File(dir, name)
                f.writeText(text, Charsets.UTF_8)
                f.absolutePath
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun write(level: String, tag: String, msg: String) {
        val now = System.currentTimeMillis()
        val entry = Entry(now, level, tag, msg.take(300))
        synchronized(ring) {
            ring.addLast(entry)
            while (ring.size > RING_MAX) ring.removeFirst()
        }
        // 落盘失败静默（仅内存模式）——v3.2.8 同约束
        try {
            val d = dir ?: return
            val line = "${timeFmt.format(Date(now))} $level [$tag] $msg\n"
            File(d, "app-${dayFmt.format(Date(now))}.log").appendText(line)
            cleanup(d)
        } catch (_: Exception) {
        }
    }

    /** 按天轮转清理（保留 KEEP_DAYS 天）。 */
    private fun cleanup(d: File) {
        val files = d.listFiles { f -> f.name.startsWith("app-") } ?: return
        if (files.size <= KEEP_DAYS) return
        files.sortedByDescending { it.name }.drop(KEEP_DAYS).forEach { it.delete() }
    }

    private companion object {
        const val RING_MAX = 500
        const val KEEP_DAYS = 7
        const val HEADER_LEN = 32
        const val EXPORT_MAX = 1 shl 20
    }
}
