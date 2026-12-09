package org.panboost.core.network

import org.json.JSONArray
import org.json.JSONObject
import org.panboost.core.domain.DriveFile

/**
 * 迅雷云盘纯函数集（v0.4）：/drive/v1/files 响应解析。
 * 字段规格经 GeZi-downloader / alist thunder 驱动实证。
 */
object XunleiKit {

    /** files → DriveFile（kind=drive#folder 为目录）。 */
    fun parseListItems(items: JSONArray?): List<DriveFile> {
        if (items == null) return emptyList()
        return (0 until items.length()).mapNotNull { i ->
            val it = items.optJSONObject(i) ?: return@mapNotNull null
            val name = it.optString("name")
            if (name.isBlank()) return@mapNotNull null
            DriveFile(
                fid = it.optString("id"),
                name = name,
                size = it.optLong("size", 0),
                isDir = it.optString("kind") == "drive#folder",
                updatedAt = it.optString("modified_time"),
            )
        }
    }

    /** 直链兜底：部分响应把可下载链接放在 medias[].link.url。 */
    fun parseMediaLink(resp: JSONObject): String? {
        val medias = resp.optJSONArray("medias") ?: return null
        for (i in 0 until medias.length()) {
            val media = medias.optJSONObject(i) ?: continue
            val url = media.optJSONObject("link")?.optString("url")
            if (!url.isNullOrBlank() && url.startsWith("http")) return url
        }
        return null
    }
}
