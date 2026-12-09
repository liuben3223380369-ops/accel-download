package org.panboost.core.data

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 公共 Download 落盘写入器（第 2 周核心：MediaStore 正统路径）。
 *
 * Kivy 时代四轮真机坑（v3.2.5~v3.2.8 的 O_RDWR 拒发、隐藏文件
 * 误判、flock EACCES、ftruncate 被拒）的总结论：Android 11+ 上
 * 应用对公共 Download 的媒体文件没有直写路径权限，唯一正统是
 * MediaStore 插入——本类即该路径的实现：
 * - API 29+：MediaStore.Downloads 插入（RELATIVE_PATH =
 *   Download/PanBoost、IS_PENDING=1）→ openOutputStream 流式
 *   写 → IS_PENDING=0 发布（文件管理器即刻可见，**零权限**）
 * - API 26-28：无 MediaStore Downloads 集合，回退 App 专属外部
 *   目录（无权限、必可写）
 *
 * 事务语义：finish() 发布；abort() 清理半成品（取消/失败路径，
 * API 29+ 删除 pending 行，26-28 删除文件）。
 */
@Singleton
class MediaStoreDownloadsWriter @Inject constructor(
    @ApplicationContext private val context: Context,
) {

    /** 一次写入事务：流 + 结束/中止句柄（成对调用，且仅一次）。 */
    class Output(
        val stream: OutputStream,
        private val finisher: () -> Unit,
        private val aborter: () -> Unit,
    ) {
        private var done = false

        fun finish() {
            check(!done) { "output already closed" }
            done = true
            stream.close()
            finisher()
        }

        fun abort() {
            check(!done) { "output already closed" }
            done = true
            try {
                stream.close()
            } catch (_: IOException) {
            }
            aborter()
        }
    }

    /**
     * 创建下载目标并打开输出流。
     *
     * @param fileName 如 "panboost_验收.bin"
     * @param mime 如 "application/octet-stream"
     * @param subDir v8.2.0 整夹下载的相对子目录（如 "剧集/第1季"），
     *               为空则落到 PanBoost 根目录。路径由调用方净化过。
     */
    fun create(fileName: String, mime: String, subDir: String = ""): Output {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            createViaMediaStore(fileName, mime, subDir)
        } else {
            createViaAppDir(fileName, subDir)
        }
    }

    // ---- API 29+：MediaStore.Downloads ----

    private fun createViaMediaStore(fileName: String, mime: String, subDir: String): Output {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, relativeDir(subDir))
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri: Uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("MediaStore insert 失败（Downloads 集合不可用）")
        val stream = resolver.openOutputStream(uri, "w")
            ?: run {
                resolver.delete(uri, null, null)
                throw IOException("MediaStore 打开输出流失败")
            }
        return Output(
            stream = stream,
            finisher = {
                resolver.update(
                    uri,
                    ContentValues().apply {
                        put(MediaStore.MediaColumns.IS_PENDING, 0)
                    },
                    null,
                    null,
                )
            },
            aborter = {
                resolver.delete(uri, null, null)
            },
        )
    }

    // ---- API 26-28：App 专属外部目录（getExternalFilesDir 永远可写）----

    private fun createViaAppDir(fileName: String, subDir: String): Output {
        val base = File(
            context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
                ?: context.filesDir,
            "PanBoost",
        )
        val dir = if (subDir.isEmpty()) base else File(base, subDir)
        dir.mkdirs()
        val file = File(dir, fileName)
        return Output(
            stream = file.outputStream(),
            finisher = { /* 目录文件即时可见，无 pending 语义 */ },
            aborter = { file.delete() },
        )
    }

    // ---- v7.9.0：可 seek 的顺序装配输出 ----

    /**
     * 打开一个"可随机写"的目标文件句柄，供顺序落盘装配器按 offset 直接写。
     *
     * 与 [create]（流式输出）的区别：本句柄暴露 [RandomAccessFile]，可以
     * seek 到任意 offset 写入——这正是"边下边写最终文件、免合并、峰值 1×"
     * 的前提。MediaStore 条目对**自己创建**的 item 允许 "rw" fd（API 29+）。
     *
     * @param resumeUri 崩溃恢复时传入上次记录的 MediaStore URI 字符串；
     *                  为 null 则新建条目。
     * @return [SeekableOutput]；若平台拒绝 "rw"（个别 ROM）返回 null，
     *         调用方应回退到 [create] 的流式合并路径。
     */
    fun openSeekable(
        fileName: String,
        mime: String,
        resumeUri: String?,
        subDir: String = "",
    ): SeekableOutput? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            openSeekableViaMediaStore(fileName, mime, resumeUri, subDir)
        } else {
            openSeekableViaAppDir(fileName, resumeUri, subDir)
        }
    }

    /** seekable 句柄：随机写 + finish/abort + 供崩溃恢复的 uri。 */
    class SeekableOutput(
        private val channel: FileChannel,
        val uriString: String?,
        private val finisher: () -> Unit,
        private val aborter: () -> Unit,
    ) {
        private var done = false

        /** 按 offset 写入一段数据（FileChannel.position 可 seek）。 */
        fun writeAt(offset: Long, data: ByteArray, len: Int) {
            check(!done) { "output already closed" }
            channel.position(offset)
            var written = 0
            while (written < len) {
                val n = channel.write(ByteBuffer.wrap(data, written, len - written))
                if (n <= 0) break
                written += n
            }
        }

        /** fsync：提交偏移只在它之后才写控制块。 */
        fun sync() {
            check(!done) { "output already closed" }
            channel.force(true)
        }

        fun length(): Long = channel.size()

        fun finish() {
            check(!done) { "output already closed" }
            done = true
            try { channel.close() } catch (_: IOException) {}
            finisher()
        }

        fun abort() {
            check(!done) { "output already closed" }
            done = true
            try { channel.close() } catch (_: IOException) {}
            aborter()
        }
    }

    private fun openSeekableViaMediaStore(
        fileName: String,
        mime: String,
        resumeUri: String?,
        subDir: String,
    ): SeekableOutput? {
        val resolver = context.contentResolver
        val uri: Uri = if (resumeUri != null) {
            try {
                Uri.parse(resumeUri)
            } catch (_: Exception) {
                return null
            }
        } else {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, relativeDir(subDir))
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return null
        }
        val pfd = try {
            resolver.openFileDescriptor(uri, "rw")
        } catch (_: Exception) {
            null
        } ?: return null
        // PFD → 可 seek 的 FileChannel：FileOutputStream(fd).channel 支持 position()
        val channel = try {
            FileOutputStream(pfd.fileDescriptor).channel
        } catch (_: Exception) {
            try { pfd.close() } catch (_: IOException) {}
            return null
        }
        return SeekableOutput(
            channel = channel,
            uriString = uri.toString(),
            finisher = {
                try { channel.close() } catch (_: IOException) {}
                pfd.close()
                resolver.update(
                    uri,
                    ContentValues().apply {
                        put(MediaStore.MediaColumns.IS_PENDING, 0)
                    },
                    null,
                    null,
                )
            },
            aborter = {
                try { channel.close() } catch (_: IOException) {}
                pfd.close()
                resolver.delete(uri, null, null)
            },
        )
    }

    private fun openSeekableViaAppDir(
        fileName: String,
        resumeUri: String?,
        subDir: String,
    ): SeekableOutput? {
        val base = File(
            context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.filesDir,
            "PanBoost",
        )
        val dir = if (subDir.isEmpty()) base else File(base, subDir)
        dir.mkdirs()
        val file = File(dir, fileName)
        return try {
            val channel = FileOutputStream(file, true).channel
            SeekableOutput(
                channel = channel,
                uriString = file.absolutePath,
                finisher = { channel.close() },
                aborter = { channel.close(); file.delete() },
            )
        } catch (_: Exception) {
            null
        }
    }

    /** 把整夹子目录拼进 MediaStore 的 RELATIVE_PATH，并二次防穿越。 */
    private fun relativeDir(subDir: String): String {
        if (subDir.isBlank()) return RELATIVE_DIR
        val safe = subDir.split('/')
            .map { it.trim() }
            .filter { it.isNotEmpty() && it != "." && it != ".." }
            .joinToString("/")
        return if (safe.isEmpty()) RELATIVE_DIR else "$RELATIVE_DIR/$safe"
    }

    private companion object {
        const val RELATIVE_DIR = "Download/PanBoost"
    }
}
