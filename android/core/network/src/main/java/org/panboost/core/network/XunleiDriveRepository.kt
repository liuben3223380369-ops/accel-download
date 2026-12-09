package org.panboost.core.network

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import org.panboost.core.domain.AccountRepository
import org.panboost.core.domain.DriveFile
import org.panboost.core.domain.DriveRepository
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 迅雷云盘仓库（v0.4：网页版令牌路线）。
 *
 * 端点与指纹经三个开源仓库核实：
 * - huaotem-bot/GeZi-downloader（XunleiConstants/XunleiClient——同源参考，
 *   实测注释最全）：网页 client_id Xqp0kJBXWhwaTpB6、Authorization
 *   Bearer <access_token>、query 必带 device_id（缺则 "device_id is
 *   empty"）、取链要 x-captcha-token（网页体系签发，与 client_id 配对）。
 * - ucmao/pan-relay（xunlei_client.py）：refresh_token → access_token
 *   端点 xluser-ssl.xunlei.com/v1/auth/token，7200s 过期，轮换持久化。
 * - alist thunder 驱动：/drive/v1/files 分页参数与 filters。
 *
 * 凭证 JSON 存账簿 token 字段（access_token/refresh_token/client_id/
 * captcha/captcha_expires_at/device_id），captcha 过期或被服务端
 * 判 required 时经 XunleiCaptchaRefresher 离屏 WebView 自动续签。
 */
@Singleton
class XunleiDriveRepository @Inject constructor(
    private val accounts: AccountRepository,
    private val captchaRefresher: XunleiCaptchaProvider,
    private val appLog: org.panboost.core.logging.AppLog,
) : DriveRepository {

    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    @Volatile
    private var cachedAccess: String? = null

    @Volatile
    private var cachedRefreshAt: Long = 0

    private fun creds(): JSONObject? = TokenKit.xunleiCredentials(accounts.getToken("xunlei"))

    private fun requireCreds(): JSONObject =
        creds()?.takeIf { it.optString("access_token").isNotEmpty() }
            ?: throw IllegalStateException("迅雷云盘未登录——请到「账号」页登录迅雷云盘")

    private fun persistCreds(c: JSONObject) {
        accounts.setToken("xunlei", c.toString())
    }

    /** access_token 7200s 过期（pan-relay 实证）——过期即刷新一次。 */
    private suspend fun ensureAccess(): JSONObject {
        val c = requireCreds()
        val now = System.currentTimeMillis()
        if (cachedAccess == c.optString("access_token") &&
            now - cachedRefreshAt < (EXPIRES_IN_MS - 120_000)
        ) {
            return c
        }
        val fresh = refreshWebToken(c)
        cachedAccess = fresh.optString("access_token")
        cachedRefreshAt = now
        return fresh
    }

    /** 网页令牌刷新：JSON body + 桌面 UA + client hints，**不带 client_secret**。 */
    private suspend fun refreshWebToken(c: JSONObject): JSONObject = withContext(Dispatchers.IO) {
        val cid = c.optString("client_id").takeIf { it.isNotEmpty() } ?: TokenKit.WEB_CLIENT_ID
        val refresh = c.optString("refresh_token")
        if (refresh.isEmpty()) return@withContext c  // 无 refresh_token：按现状用
        val body = JSONObject()
            .put("grant_type", "refresh_token")
            .put("client_id", cid)
            .put("refresh_token", refresh)
        val req = Request.Builder()
            .url("https://xluser-ssl.xunlei.com/v1/auth/token")
            .header("Content-Type", "application/json")
            .header("Accept", "application/json, text/plain, */*")
            .header("User-Agent", DESKTOP_UA)
            .header("Origin", "https://pan.xunlei.com")
            .header("Referer", "https://pan.xunlei.com/")
            .header("X-Client-Id", cid)
            .header("Sec-Ch-Ua", SEC_CH_UA)
            .header("Sec-Ch-Ua-Mobile", "?0")
            .header("Sec-Ch-Ua-Platform", "\"Windows\"")
            .post(body.toString().toRequestBody("application/json".toMediaType()))
            .build()
        try {
            client.newCall(req).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    appLog.info("xunlei", "刷新令牌 HTTP ${resp.code}")
                    return@use c
                }
                val json = JSONObject(text)
                val access = json.optString("access_token").takeIf { it.isNotEmpty() }
                    ?: return@use c
                c.put("access_token", access)
                val newRefresh = json.optString("refresh_token")
                if (newRefresh.isNotEmpty()) c.put("refresh_token", newRefresh)
                json.optLong("expires_in", 0).takeIf { it > 0 }?.let { c.put("expires_in", it) }
                persistCreds(c)
                appLog.info("xunlei", "网页令牌刷新成功")
            }
        } catch (e: Exception) {
            appLog.info("xunlei", "刷新令牌异常 ${e.message?.take(60)}")
        }
        c
    }

    override suspend fun listFiles(pdirFid: String): List<DriveFile> = withContext(Dispatchers.IO) {
        val files = mutableListOf<DriveFile>()
        var pageToken = ""
        for (page in 0 until 20) {
            val query = StringBuilder("?__type=drive&refresh=true&__sync=true")
                .append("&parent_id=").append(java.net.URLEncoder.encode(pdirFid, "UTF-8"))
                .append("&limit=100&with_audit=true")
                .append("&filters=").append(
                    java.net.URLEncoder.encode(NOT_TRASHED_FILTER, "UTF-8")
                )
            if (pageToken.isNotEmpty()) query.append("&page_token=").append(pageToken)
            val resp = requestPan("GET", "https://api-pan.xunlei.com/drive/v1/files$query")
            files += XunleiKit.parseListItems(resp.optJSONArray("files"))
            pageToken = resp.optString("next_page_token").orEmpty()
            if (pageToken.isBlank()) break
        }
        files
    }

    override suspend fun getDownloadUrl(fid: String): String =
        getDownloadUrls(fid, 1).firstOrNull() ?: throw IllegalStateException("迅雷云盘直链解析失败")

    override suspend fun getDownloadUrls(fid: String, count: Int): List<String> =
        withContext(Dispatchers.IO) {
            val resp = requestPan(
                "GET",
                "https://api-pan.xunlei.com/drive/v1/files/$fid?with_audit=true",
            )
            val link = resp.optString("web_content_link").takeIf { it.startsWith("http") }
                ?: XunleiKit.parseMediaLink(resp)
            if (link == null) {
                throw IllegalStateException("迅雷云盘直链解析失败：${resp.optString("error_code")}")
            }
            listOf(link)
        }

    // ---------- 统一请求（device_id / captcha / 重试） ----------

    private suspend fun requestPan(method: String, url: String): JSONObject {
        // 首发按现有凭证；captcha_required / captcha_invalid 时自动续签重试一次
        val first = requestOnce(method, url, requireCreds())
        val errCode = first.optString("error_code")
        if (errCode.isEmpty() || errCode == "0") return first
        if (errCode != "9" && !first.optString("error").contains("captcha")) return first
        appLog.info("xunlei", "captcha_required → 离屏续签后重试")
        val refreshed = refreshCaptcha(requireCreds()) ?: return first
        return requestOnce(method, url, refreshed)
    }

    private suspend fun requestOnce(method: String, url: String, c: JSONObject): JSONObject {
        val cid = c.optString("client_id").takeIf { it.isNotEmpty() } ?: TokenKit.WEB_CLIENT_ID
        val access = ensureAccess().optString("access_token")
        val deviceId = c.optString("device_id").takeIf { it.isNotEmpty() }
            ?: c.optString("cookie_device_id").orEmpty()
        // device_id 与 client_id 为实测必带（缺则 "device_id is empty"）
        val fullUrl = if (url.contains("?")) {
            "$url&client_id=$cid&device_id=${java.net.URLEncoder.encode(deviceId, "UTF-8")}"
        } else {
            "$url?client_id=$cid&device_id=${java.net.URLEncoder.encode(deviceId, "UTF-8")}"
        }
        val b = Request.Builder()
            .url(fullUrl)
            .header("Accept", "application/json;charset=UTF-8")
            .header("User-Agent", DESKTOP_UA)
            .header("Origin", "https://pan.xunlei.com")
            .header("Referer", "https://pan.xunlei.com/")
            .header("Authorization", "Bearer $access")
            .header("X-Client-Id", cid)
        if (deviceId.isNotEmpty()) b.header("X-Device-Id", deviceId)
        val cap = c.optString("captcha")
        if (cap.isNotEmpty() && !captchaExpired(c)) b.header("X-Captcha-Token", cap)
        val req = (if (method == "POST") {
            b.post("{}".toRequestBody("application/json".toMediaType()))
        } else {
            b.get()
        }).build()
        client.newCall(req).execute().use { resp ->
            val text = resp.body?.string().orEmpty()
            if (resp.code == 401 || resp.code == 403) {
                throw IllegalStateException("迅雷云盘登录已过期——请到「账号」页重新登录")
            }
            val json = try { JSONObject(text) } catch (_: Throwable) { JSONObject() }
            if (!resp.isSuccessful && json.length() == 0) {
                throw IllegalStateException("迅雷云盘 API HTTP ${resp.code}")
            }
            return json
        }
    }

    private fun captchaExpired(c: JSONObject): Boolean {
        val exp = c.optLong("captcha_expires_at", 0L)
        return exp > 0 && System.currentTimeMillis() > exp
    }

    /** 离屏 WebView 续签 captcha 并回写账簿。 */
    private suspend fun refreshCaptcha(c: JSONObject): JSONObject? {
        val cid = c.optString("client_id").takeIf { it.isNotEmpty() } ?: TokenKit.WEB_CLIENT_ID
        val raw = captchaRefresher.refresh(cid) ?: return null
        val obj = try { JSONObject(raw) } catch (_: Throwable) { return null }
        val cap = obj.optString("captcha")
        if (cap.isEmpty()) return null
        c.put("captcha", cap)
        c.put("captcha_expires_at", obj.optLong("captcha_expires_at", 0L))
        obj.optString("device_id").takeIf { it.isNotEmpty() }?.let { c.put("device_id", it) }
        persistCreds(c)
        return c
    }

    private companion object {
        const val EXPIRES_IN_MS = 7200L * 1000
        const val DESKTOP_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        const val SEC_CH_UA =
            "\"Google Chrome\";v=\"131\", \"Chromium\";v=\"131\", \"Not_A Brand\";v=\"24\""
        const val NOT_TRASHED_FILTER = "{\"trashed\":{\"eq\":false}}"
    }
}
