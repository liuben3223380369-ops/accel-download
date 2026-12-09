package org.panboost.core.network

import org.json.JSONArray
import org.json.JSONObject
import org.panboost.core.domain.DriveFile

/**
 * 123云盘纯函数集（v0.4）：/b/api/file/list/new 响应解析。
 * 字段规格经 alist / OpenList drivers/123 实证（键名大写驼峰）。
 */
object Pan123Kit {

    /** data.InfoList → DriveFile；同时回传每个条目的原始 JSON（文件非目录）
     *  供仓库缓存 etag/s3keyFlag/size/type——download_info 直链必需。 */
    fun parseInfoList(items: JSONArray?): List<Pair<DriveFile, JSONObject?>> {
        if (items == null) return emptyList()
        return (0 until items.length()).mapNotNull { i ->
            val it = items.optJSONObject(i) ?: return@mapNotNull null
            val name = it.optString("FileName")
            if (name.isBlank()) return@mapNotNull null
            val file = DriveFile(
                fid = it.optLong("FileId", 0).toString(),
                name = name,
                size = it.optLong("Size", 0),
                isDir = it.optInt("Type", 0) == 1,
                updatedAt = it.optString("UpdateAt"),
            )
            file to (if (!file.isDir) it else null)
        }
    }
}
