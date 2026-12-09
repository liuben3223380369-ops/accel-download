package org.panboost.core.network

import org.json.JSONObject

/**
 * Cookie / 直链解析纯函数工具集（v5.4.1：从 NetworkModule 内部类与
 * QuarkDriveRepository 私有方法提炼——单一定义点 + JVM 可单测）。
 *
 * 全部为无副作用纯函数：mergeCookie/setKv/extractDownloadUrl。
 */
object CookieKit {

    /** 把完整 Cookie 串拆成 `k=v` 键值对（忽略空片段/Set-Cookie 属性）。 */
    fun pairs(cookie: String?): List<String> =
        cookie.orEmpty().split(";")
            .map { it.trim() }
            .filter {
                val k = it.substringBefore("=").trim()
                k.isNotEmpty() && it.contains("=") && k.lowercase() !in COOKIE_ATTRIBUTES
            }

    private val COOKIE_ATTRIBUTES = setOf(
        "path", "domain", "max-age", "expires", "secure", "httponly", "samesite",
    )

    /**
     * v0.5：粘贴 Cookie 清洗——真机 errno=-6 的第一嫌疑。
     *
     * 用户常从 DevTools 复制整行请求头（带 `Cookie:` 前缀）、带
     * 换行 / 引号 / Set-Cookie 属性。百度收到 `Cookie: Cookie: BDUSS=…`
     * 一类畸形串即报「未登录或者无效的登录」。入库前统一清洗：
     * 剥 `Cookie:` 前缀（反复剥）、去换行/制表符、剥首尾引号、
     * 丢属性片段（Path=/ 等）与空片段。
     */
    fun sanitize(raw: String?): String {
        if (raw.isNullOrBlank()) return ""
        var s = raw.trim()
        while (true) {
            val m = COOKIE_PREFIX_RE.find(s) ?: break
            s = s.substring(m.range.last + 1).trim()
        }
        s = s.trim('"', '\'').replace(Regex("[\\r\\n\\t]+"), " ")
        return s.split(";")
            .map { it.trim() }
            .filter { p ->
                val k = p.substringBefore("=").trim().lowercase()
                p.contains("=") && k.isNotEmpty() && k !in COOKIE_ATTRIBUTES
            }
            .joinToString("; ")
    }

    private val COOKIE_PREFIX_RE = Regex("""(?i)^\s*cookie\s*:""")

    /**
     * v0.5：Cookie 指纹（日志专用，不落完整值）——排查 -6 时
     * 确认到底带了哪些键、值长什么样（首尾 3 字符 + 长度）。
     */
    fun fingerprint(cookie: String?): String =
        pairs(cookie).joinToString(" ") { p ->
            val k = p.substringBefore("=").trim()
            val v = p.substringAfter("=").trim()
            "$k(${v.length}c ${v.take(3)}…${v.takeLast(3)})"
        }.ifEmpty { "（空）" }

    /** 快照合并（live 优先，快照补缺键）。 */
    fun mergeCookie(live: String, snapshot: String): String {
        if (live.isBlank()) return snapshot.trim()
        if (snapshot.isBlank()) return live
        val kv = linkedMapOf<String, String>()
        for (c in snapshot.split(";")) {
            val k = c.substringBefore("=").trim()
            if (k.isNotEmpty()) kv[k] = c.substringAfter("=").trim()
        }
        for (c in live.split(";")) {
            val k = c.substringBefore("=").trim()
            if (k.isNotEmpty()) kv[k] = c.substringAfter("=").trim()
        }
        return kv.entries.joinToString("; ") { "${it.key}=${it.value}" }
    }

    /** Cookie 串里覆盖/追加一个键值（保活合并用）。 */
    fun setKv(cookie: String, k: String, v: String): String {
        val parts = cookie.split("; ").filter { it.isNotBlank() }.toMutableList()
        val idx = parts.indexOfFirst {
            it.substringBefore("=").trim().equals(k, ignoreCase = true)
        }
        val kv = "$k=$v"
        if (idx >= 0) parts[idx] = kv else parts.add(kv)
        return parts.joinToString("; ")
    }

    /**
     * 三形态 download_url 提取（v5.3.1 真机日志实锤修正后提炼）。
     *
     * - 对象数组（当前夸克形态）：[{fid, file_name, download_url}]
     * - 旧裸数组（v3.2.8 时代）：[fid, name, url, size]
     * - 单对象：{download_url}
     */
    fun extractDownloadUrl(data: Any?): String {
        return when (data) {
            is org.json.JSONArray -> {
                for (i in 0 until data.length()) {
                    val o = data.optJSONObject(i) ?: continue
                    val u = o.optString("download_url")
                    if (u.startsWith("http")) return u
                }
                data.optString(2).takeIf { it.startsWith("http") } ?: ""
            }
            is JSONObject -> data.optString("download_url")
                .takeIf { it.startsWith("http") } ?: ""
            else -> ""
        }
    }
}
