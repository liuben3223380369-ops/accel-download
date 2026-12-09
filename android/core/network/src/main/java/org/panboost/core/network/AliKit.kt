package org.panboost.core.network

import org.json.JSONArray
import org.json.JSONObject
import org.panboost.core.domain.DriveFile

/**
 * 阿里云盘纯函数集（v0.4）：/adrive/v3/file/list 响应解析。
 * 规格经 messense/aliyundrive-webdav v1.11 实证。
 */
object AliKit {

    /** items → DriveFile（type=folder 为目录）。 */
    fun parseListItems(items: JSONArray?): List<DriveFile> {
        if (items == null) return emptyList()
        return (0 until items.length()).mapNotNull { i ->
            val it = items.optJSONObject(i) ?: return@mapNotNull null
            val name = it.optString("name")
            if (name.isBlank()) return@mapNotNull null
            DriveFile(
                fid = it.optString("file_id"),
                name = name,
                size = it.optLong("size", 0),
                isDir = it.optString("type") == "folder",
                updatedAt = it.optString("updated_at"),
            )
        }
    }
}
