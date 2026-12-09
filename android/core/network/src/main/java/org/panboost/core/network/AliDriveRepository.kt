package org.panboost.core.network

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import org.panboost.core.domain.AccountRepository
import org.panboost.core.domain.DriveFile
import org.panboost.core.domain.DriveRepository
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 阿里云盘仓库（v0.4：Web 端同源 API）。
 *
 * 端点全部经 messense/aliyundrive-webdav v1.11（Web 路线，长期实战）
 * 与 alipan.com 官方 Web 包（6.8.12-web bundle）双源核实：
 * - 刷新：POST api.aliyundrive.com/token/refresh（仅 refresh_token，
 *   无 client_id——Web 应用自己就这么刷）；响应含 access_token /
 *   refresh_token（轮换）/ expires_in（7200s）/ default_drive_id。
 * - 列表：POST /adrive/v3/file/list（marker 分页）。
 * - 直链：POST /v2/file/get_download_url → url。
 * - 头部：Authorization Bearer + Origin/Referer——**无需设备签名**。
 */
@Singleton
class AliDriveRepository @Inject constructor(
    private val accounts: AccountRepository,
    private val appLog: org.panboost.core.logging.AppLog,
) : DriveRepository {

    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    @Volatile
    private var accessToken: String? = null

    /** access_token 到期时刻（epoch ms）——提前 200s 判过期（webdav 同款）。 */
    @Volatile
    private var expiresAt: Long = 0

    @Volatile
    private var driveId: String = ""

    private val tokenMutex = Mutex()

    private fun refreshToken(): String? = TokenKit.alipanRefreshToken(accounts.getToken("alipan"))

    /** 刷新 access_token（Web 同源端点），drive_id 直接来自响应。 */
    private suspend fun ensureAccessToken(force: Boolean = false): String = tokenMutex.withLock {
        val now = System.currentTimeMillis()
        if (!force && accessToken != null && now < expiresAt) return accessToken!!
        val refresh = refreshToken()
            ?: throw IllegalStateException("阿里云盘未登录——请到「账号」页登录阿里云盘")
        withContext(Dispatchers.IO) {
            val body = JSONObject().put("refresh_token", refresh)
            val resp = postJson("https://api.aliyundrive.com/token/refresh", body, auth = null)
            val newAccess = resp.optString("access_token")
            if (newAccess.isBlank()) {
                throw IllegalStateException(
                    "阿里云盘登录已过期——请到「账号」页重新登录（刷新令牌被服务端拒绝）"
                )
            }
            // 服务端轮换 refresh_token——回写保持长期免登录
            val newRefresh = resp.optString("refresh_token")
            if (newRefresh.isNotBlank() && newRefresh != refresh) {
                accounts.setToken("alipan", newRefresh)
            }
            accessToken = newAccess
            expiresAt = now + (resp.optLong("expires_in", 7200) - 200) * 1000
            val did = resp.optString("default_drive_id")
            if (did.isNotBlank()) driveId = did
            appLog.info("alipan", "token 刷新成功")
            newAccess
        }
    }

    private suspend fun ensureDriveId(): String {
        if (driveId.isNotEmpty()) return driveId
        val auth = ensureAccessToken()
        val resp = postJson("https://api.aliyundrive.com/v2/user/get", JSONObject(), auth)
        driveId = resp.optString("default_drive_id")
            .takeIf { it.isNotBlank() }
            ?: resp.optString("resource_drive_id")
            ?: ""
        if (driveId.isBlank()) {
            throw IllegalStateException("阿里云盘 drive_id 获取失败——请重新登录")
        }
        return driveId
    }

    override suspend fun listFiles(pdirFid: String): List<DriveFile> = withContext(Dispatchers.IO) {
        val files = mutableListOf<DriveFile>()
        var marker = ""
        for (page in 0 until 20) {
            val auth = ensureAccessToken()
            val drive = ensureDriveId()
            val body = JSONObject()
                .put("drive_id", drive)
                .put("parent_file_id", pdirFid)
                .put("limit", 200)
                .put("all", false)
                .put("fields", "*")
                .put("order_by", "updated_at")
                .put("order_direction", "DESC")
                .put("marker", marker)
                .put("image_thumbnail_process", "image/resize,w_400/format,jpeg")
                .put("video_thumbnail_process", "video/snapshot,t_0,f_jpg,ar_auto,w_300")
            val resp = try {
                postJson("https://api.aliyundrive.com/adrive/v3/file/list", body, auth)
            } catch (e: IllegalStateException) {
                // AccessTokenInvalid → 强制刷新一次再试（未登录的报错原样上抛）
                if (e.message?.contains("已过期") == true) {
                    val fresh = ensureAccessToken(force = true)
                    postJson(
                        "https://api.aliyundrive.com/adrive/v3/file/list",
                        body.put("marker", marker), fresh,
                    )
                } else {
                    throw e
                }
            }
            files += AliKit.parseListItems(resp.optJSONArray("items"))
            marker = resp.optString("next_marker").orEmpty()
            if (marker.isBlank()) break
        }
        files
    }

    override suspend fun getDownloadUrl(fid: String): String =
        getDownloadUrls(fid, 1).firstOrNull()
            ?: throw IllegalStateException("阿里云盘直链解析失败")

    override suspend fun getDownloadUrls(fid: String, count: Int): List<String> =
        withContext(Dispatchers.IO) {
            val auth = ensureAccessToken()
            val drive = ensureDriveId()
            val body = JSONObject()
                .put("drive_id", drive)
                .put("file_id", fid)
            val resp = postJson("https://api.aliyundrive.com/v2/file/get_download_url", body, auth)
            val url = resp.optString("url").takeIf { it.startsWith("http") }
                ?: resp.optString("download_url").takeIf { it.startsWith("http") }
            if (url == null) {
                throw IllegalStateException(
                    "阿里云盘直链解析失败：${resp.optString("code")} ${resp.optString("message")}"
                )
            }
            listOf(url)
        }

    // ---------- HTTP ----------

    private fun baseHeaders(auth: String?): Request.Builder {
        val b = Request.Builder()
            .header("Content-Type", "application/json")
            .header("Accept", "application/json")
            .header("Origin", "https://www.alipan.com")
            .header("Referer", "https://www.alipan.com/")
            .header("User-Agent", WEB_UA)
            .header("x-request-id", UUID.randomUUID().toString())
        if (!auth.isNullOrBlank()) b.header("Authorization", "Bearer $auth")
        return b
    }

    private fun postJson(url: String, body: JSONObject, auth: String?): JSONObject {
        val req = baseHeaders(auth)
            .url(url)
            .post(body.toString().toRequestBody("application/json".toMediaType()))
            .build()
        client.newCall(req).execute().use { resp ->
            val text = resp.body?.string().orEmpty()
            if (resp.code == 401 || resp.code == 403) {
                throw IllegalStateException("阿里云盘登录已过期——请到「账号」页重新登录")
            }
            val json = try { JSONObject(text) } catch (_: Throwable) { JSONObject() }
            val code = json.optString("code")
            if (code in setOf("AccessTokenInvalid", "AccessTokenExpired", "I400JD")) {
                throw IllegalStateException("阿里云盘登录已过期——请到「账号」页重新登录")
            }
            if (!resp.isSuccessful) {
                throw IllegalStateException(
                    "阿里云盘 API HTTP ${resp.code}——${json.optString("message")}"
                )
            }
            return json
        }
    }

    private companion object {
        const val WEB_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"
    }
}
