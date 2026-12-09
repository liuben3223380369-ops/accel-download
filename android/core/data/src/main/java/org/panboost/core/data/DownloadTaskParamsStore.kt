package org.panboost.core.data

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 下载任务参数存储（v7.5.0）。
 *
 * 解决的问题：WorkManager 的 WorkInfo **只暴露进度/结果，不暴露
 * inputData**，所以下载屏把任务映射回 DownloadTask 时拿不到真实
 * URL——旧实现只能填 `mock://文件名`，导致「失败任务点重试」被
 * 当成模拟下载（v5.3.3 修过一次，但 toTask 又把它带回来了）；
 * 更要命的是没有 fid 就没法在直链过期后回网盘重解析。
 *
 * 本类按 workId 持久化任务参数（JSON 落 filesDir，上限 300 条），
 * 让「重试」「进程被杀后恢复」都能拿到完整上下文。
 */
@Singleton
class DownloadTaskParamsStore @Inject constructor(
    @ApplicationContext context: Context,
) {

    /** 一份任务的完整下载上下文。 */
    data class Params(
        val url: String,
        val extraUrls: List<String> = emptyList(),
        val fid: String = "",
        val panKey: String = "",
        val threads: String = "512",
        val fileName: String = "",
        val mime: String = "application/octet-stream",
        /** v8.2.0：整夹下载的相对路径（含子目录），单文件为空。 */
        val relativePath: String = "",
    )

    private val file = File(context.filesDir, "download-params.json")
    private val lock = Any()

    fun put(id: String, p: Params) = synchronized(lock) {
        val root = read()
        root.put(
            id,
            JSONObject().apply {
                put("ts", System.currentTimeMillis())
                put("url", p.url)
                put("extraUrls", JSONArray(p.extraUrls))
                put("fid", p.fid)
                put("panKey", p.panKey)
                put("threads", p.threads)
                put("fileName", p.fileName)
                put("mime", p.mime)
                put("relativePath", p.relativePath)
            },
        )
        write(trim(root))
    }

    fun get(id: String): Params? = synchronized(lock) {
        val o = read().optJSONObject(id) ?: return null
        Params(
            url = o.optString("url"),
            extraUrls = o.optJSONArray("extraUrls")?.let { arr ->
                (0 until arr.length()).mapNotNull { arr.optString(it) }
            }.orEmpty(),
            fid = o.optString("fid"),
            panKey = o.optString("panKey"),
            threads = o.optString("threads", "512"),
            fileName = o.optString("fileName"),
            mime = o.optString("mime", "application/octet-stream"),
            relativePath = o.optString("relativePath"),
        )
    }

    fun remove(id: String) = synchronized(lock) {
        val root = read()
        root.remove(id)
        write(root)
    }

    private fun read(): JSONObject = try {
        if (file.exists()) JSONObject(file.readText()) else JSONObject()
    } catch (_: Exception) {
        JSONObject()
    }

    private fun write(root: JSONObject) {
        try {
            file.writeText(root.toString())
        } catch (_: Exception) {
        }
    }

    /** 上限 300 条：按写入时间保留最新（防止无限膨胀）。 */
    private fun trim(root: JSONObject): JSONObject {
        if (root.length() <= MAX_ENTRIES) return root
        val all = root.keys().asSequence()
            .mapNotNull { k -> root.optJSONObject(k)?.let { k to it } }
            .sortedByDescending { it.second.optLong("ts") }
            .take(MAX_ENTRIES)
        val fresh = JSONObject()
        all.forEach { (k, v) -> fresh.put(k, v) }
        return fresh
    }

    private companion object {
        const val MAX_ENTRIES = 300
    }
}
