package org.panboost.core.network

import org.json.JSONObject
import java.util.zip.CRC32

/**
 * Token 会话纯函数集（v0.4：阿里/迅雷/123 Token 采集与解析）。
 *
 * 全部无副作用——单测直接覆盖；仓库层只做 IO 编排。
 */
object TokenKit {

    // ---------- 通用 JWT ----------

    /**
     * JWT 中段（payload）解码，失败返回 null。
     * 迅雷 sessionid / 123 authorToken / 阿里 access_token 均为 JWT。
     */
    fun jwtPayload(token: String?): JSONObject? {
        val t = token.orEmpty().trim()
        val parts = t.split(".")
        if (parts.size < 2) return null
        return try {
            val payload = parts[1]
                .replace('-', '+')
                .replace('_', '/')
            val padded = payload + "=".repeat((4 - payload.length % 4) % 4)
            val decoded = String(java.util.Base64.getDecoder().decode(padded))
            JSONObject(decoded)
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * 从 JWT 提取指定字段字符串（迅雷 access_token 等）。
     */
    fun jwtString(token: String?, field: String): String? =
        jwtPayload(token)?.optString(field)?.takeIf { it.isNotEmpty() }

    // ---------- 阿里云盘 ----------

    /**
     * alipan.com Web 端 localStorage.token 是 JSON 串
     * （含 refresh_token / access_token / token_type）——取 refresh_token。
     * 若用户粘贴的就是裸 refresh_token 也接受（以 eyJ 开头校验）。
     */
    fun alipanRefreshToken(raw: String?): String? {
        val s = raw.orEmpty().trim().trim('"')
        if (s.isEmpty()) return null
        if (s.startsWith("{")) {
            return try {
                JSONObject(s).optString("refresh_token").takeIf { it.isNotEmpty() }
            } catch (_: Throwable) {
                null
            }
        }
        // 裸 JWT 形式的 refresh token（三段式或长随机串）——原样接受
        return s.takeIf { it.length > 20 }
    }

    // ---------- 迅雷云盘 ----------

    /**
     * 迅雷 Web 端登录态（GeZi 下载器 XunleiTokenScript 实证同款）：
     * localStorage 键 credentials_Xqp0kJBXWhwaTpB6（多账号带 @<sub>
     * 后缀，sub 在 current_sub），值是 JSON 含 access_token /
     * refresh_token / sub；同页还有 captcha_<clientId>（token+expires_at）
     * 与 deviceid。本方法从登录页抓回的 storage JSON 布局里解析。
     *
     * @param storageJson 登录 WebView 回传的 {key: value} 平面 JSON
     * @return 迅雷凭证 JSON（含 access_token/refresh_token/captcha/
     *         captchaExpiresAt/deviceId/cookieDeviceId），无有效令牌返回 null
     */
    fun xunleiCredentials(storageJson: String?): JSONObject? {
        val root = try { JSONObject(storageJson.orEmpty()) } catch (_: Throwable) { return null }
        val sub = root.optString("current_sub").takeIf { it.isNotEmpty() }
        val cid = root.optString("xunlei_client_id").takeIf { it.isNotEmpty() } ?: WEB_CLIENT_ID
        val candidates = buildList {
            if (!sub.isNullOrEmpty()) add("credentials_${cid}@$sub")
            add("credentials_$cid")
        }
        for (key in candidates) {
            val cred = unwrapCredential(root.opt(key))
            if (cred != null && cred.optString("access_token").isNotEmpty()) {
                cred.put("client_id", cid)
                // captcha 与 deviceid 是成对签发的（GeZi 实证）
                val cap = captchaFromStorage(root, cid)
                if (cap != null) {
                    cred.put("captcha", cap.first)
                    cred.put("captcha_expires_at", cap.second)
                }
                root.optString("deviceid").takeIf { it.isNotEmpty() }?.let { cred.put("device_id", it) }
                root.optString("cookie_deviceid").takeIf { it.isNotEmpty() }
                    ?.let { cred.put("cookie_device_id", it) }
                return cred
            }
        }
        // 兜底：任意 credentials_/xunlei 键里带 access_token 的对象
        val keys = root.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val lk = k.lowercase()
            if (!lk.contains("credential") && !lk.contains("xunlei")) continue
            val cred = unwrapCredential(root.opt(k))
            if (cred != null && cred.optString("access_token").isNotEmpty()) return cred
        }
        return null
    }

    /** 凭证值可能被字符串/数组包几层，逐层解到含 access_token 的对象。 */
    private fun unwrapCredential(raw: Any?, depth: Int = 0): JSONObject? {
        if (raw == null || depth > 4) return null
        return when (raw) {
            is String -> {
                val s = raw.trim()
                if (s.startsWith("{")) {
                    try { unwrapCredential(JSONObject(s), depth + 1) } catch (_: Throwable) { null }
                } else null
            }
            is org.json.JSONArray -> {
                for (i in 0 until raw.length()) {
                    unwrapCredential(raw.opt(i), depth + 1)?.let { return it }
                }
                null
            }
            is JSONObject -> {
                if (raw.optString("access_token").isNotEmpty() ||
                    raw.optString("accessToken").isNotEmpty()
                ) {
                    // 归一字段名
                    if (raw.optString("access_token").isEmpty() &&
                        raw.optString("accessToken").isNotEmpty()
                    ) {
                        raw.put("access_token", raw.optString("accessToken"))
                    }
                    if (raw.optString("refresh_token").isEmpty() &&
                        raw.optString("refreshToken").isNotEmpty()
                    ) {
                        raw.put("refresh_token", raw.optString("refreshToken"))
                    }
                    raw
                } else {
                    for (k in listOf("credentials", "token", "data", "auth", "value")) {
                        unwrapCredential(raw.opt(k), depth + 1)?.let { return it }
                    }
                    null
                }
            }
            else -> null
        }
    }

    /** captcha_<clientId> 键的值（JSON：token + expires_at）。 */
    private fun captchaFromStorage(root: JSONObject, clientId: String): Pair<String, Long>? {
        val keys = listOf("captcha_$clientId", "captcha_$WEB_CLIENT_ID")
        for (k in keys) {
            val v = root.opt(k) as? String ?: continue
            val o = try { JSONObject(v) } catch (_: Throwable) { continue }
            val token = o.optString("token").takeIf { it.length >= 16 } ?: continue
            val exp = o.optLong("expires_at", 0L)
            return token to exp
        }
        return null
    }

    /** 网页版 client_id（GeZi XunleiConstants.ClientId 同源：站点打包产物 host 分支表）。 */
    const val WEB_CLIENT_ID = "Xqp0kJBXWhwaTpB6"

    /**
     * 从 access_token JWT 取 aud（签发客户端）——client_id 必须与之一致，
     * 硬编码会在 aud 不同时被判 400（GeZi 实测注释）。
     */
    fun xunleiClientId(accessToken: String?): String =
        jwtString(accessToken, "aud")?.takeIf { it.length in 8..64 } ?: WEB_CLIENT_ID

    // ---------- 123云盘 ----------

    /**
     * 123pan.com Web 端 localStorage.authorToken（JWT）——原样作为
     * Authorization Bearer；粘贴裸 Token 亦接受。
     */
    fun pan123Token(raw: String?): String? {
        val s = raw.orEmpty().trim().trim('"')
        return s.takeIf { it.length > 20 }
    }

    /**
     * 123 云盘请求签名（alist signPath 原样复刻）：
     * table 把 "202601021504"（北京时间 yyyyMMddHHmm）逐位映射成字母，
     * CRC32 得 timeSign；再对 "timestamp|random|path|os|version|timeSign"
     * CRC32 得 dataSign。
     *
     * @return Pair(timeSign, "timestamp-random-dataSign")——两个 query 参数。
     */
    fun pan123Sign(
        path: String,
        os: String,
        version: String,
        timestampSeconds: Long,
        random: String,
        beijingTimeYyyyMMddHHmm: String,
    ): Pair<String, String> {
        val table = "adefghlmyijnopkqrstubcvwsz".toCharArray()
        val nowStr = beijingTimeYyyyMMddHHmm.toCharArray()
        for (i in nowStr.indices) {
            nowStr[i] = table[nowStr[i] - '0']
        }
        val timeSign = crc32Of(String(nowStr))
        val data = listOf(timestampSeconds.toString(), random, path, os, version, timeSign)
            .joinToString("|")
        val dataSign = crc32Of(data)
        return timeSign to listOf(timestampSeconds.toString(), random, dataSign).joinToString("-")
    }

    private fun crc32Of(s: String): String {
        val crc = CRC32()
        crc.update(s.toByteArray(Charsets.ISO_8859_1))
        return crc.value.toString()
    }

    /**
     * 123 直链嵌套解析：DownloadUrl 的 query "params" 是 base64 的
     * 真实直链（alist Link 同款）；无 params 时原样返回。
     */
    fun pan123RealDownloadUrl(downloadUrl: String): String = try {
        val params = java.net.URI(downloadUrl).rawQuery
            ?.split("&")
            ?.map { it.split("=", limit = 2) }
            ?.firstOrNull { it[0] == "params" && it.size == 2 }
            ?.get(1)
            .orEmpty()
        if (params.isEmpty()) downloadUrl
        else {
            val decoded = String(
                java.util.Base64.getDecoder().decode(params),
                Charsets.UTF_8,
            )
            if (decoded.startsWith("http")) decoded else downloadUrl
        }
    } catch (_: Throwable) {
        downloadUrl
    }
}
