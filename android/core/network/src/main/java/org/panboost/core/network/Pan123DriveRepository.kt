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
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 123云盘仓库（v0.4：Web 端 authorToken 直连）。
 *
 * 端点与签名经 alist / OpenList drivers/123 源码核实（两分支实现一致）：
 * - 列表：GET https://yun.123pan.com/b/api/file/list/new（Page/Next 分页，
 *   query 需带 signPath 的 CRC32 签名两参数）。
 * - 直链：POST /b/api/file/download_info（body 带 etag/s3keyFlag/size/type）
 *   → data.DownloadUrl（可能嵌 base64 params）→ 302 到真实 CDN 链。
 * - 头部：Authorization Bearer <authorToken> + platform:web + App-Version:3
 *   + LoginUuid；authorToken 为 www.123pan.com Web 端 localStorage 键
 *   （官方 bundle 实证）。
 */
@Singleton
class Pan123DriveRepository @Inject constructor(
    private val accounts: AccountRepository,
    private val appLog: org.panboost.core.logging.AppLog,
) : DriveRepository {

    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .followRedirects(false)
        .build()

    private val linkClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .followRedirects(false)
        .build()

    private fun token(): String = TokenKit.pan123Token(accounts.getToken("pan123"))
        ?: throw IllegalStateException("123云盘未登录——请到「账号」页登录123云盘")

    private fun loginUuid(): String = UUID.randomUUID().toString()

    /** 文件元数据缓存（download_info 需要 etag/s3keyFlag/size/type）。 */
    private val metaCache = java.util.concurrent.ConcurrentHashMap<String, JSONObject>()

    override suspend fun listFiles(pdirFid: String): List<DriveFile> = withContext(Dispatchers.IO) {
        val files = mutableListOf<DriveFile>()
        var page = 1
        for (round in 0 until 20) {
            val raw = StringBuilder(
                "/b/api/file/list/new?driveId=0&limit=100&next=0&orderBy=file_id" +
                    "&orderDirection=desc&parentFileId=" +
                    java.net.URLEncoder.encode(pdirFid, "UTF-8") +
                    "&trashed=false&SearchData=&Page=$page&OnlyLookAbnormalFile=0" +
                    "&event=homeListFile&operateType=4&inDirectSpace=false"
            )
            val resp = getJson(signedUrl(raw.toString()))
            val data = resp.optJSONObject("data") ?: break
            val parsed = Pan123Kit.parseInfoList(data.optJSONArray("InfoList"))
            for ((file, meta) in parsed) {
                meta?.let { metaCache[file.fid] = it }
                files += file
            }
            if (data.optString("Next") == "-1" || parsed.isEmpty()) break
            page++
        }
        files
    }

    override suspend fun getDownloadUrl(fid: String): String =
        getDownloadUrls(fid, 1).firstOrNull() ?: throw IllegalStateException("123云盘直链解析失败")

    override suspend fun getDownloadUrls(fid: String, count: Int): List<String> =
        withContext(Dispatchers.IO) {
            // download_info 需要 etag/s3keyFlag 等字段——优先取列表时缓存的元数据
            val item = metaCache[fid] ?: findFileMeta(fid)
                ?: throw IllegalStateException("123云盘找不到文件 $fid——请刷新列表后重试")
            val body = JSONObject()
                .put("driveId", 0)
                .put("etag", item.optString("Etag"))
                .put("fileId", fid.toLongOrNull() ?: 0L)
                .put("fileName", item.optString("FileName"))
                .put("s3keyFlag", item.optString("S3KeyFlag"))
                .put("size", item.optLong("Size", 0))
                .put("type", item.optInt("Type", 0))
            val resp = postJson(signedUrl("/b/api/file/download_info"), body)
            val url = resp.optJSONObject("data")?.optString("DownloadUrl")
                ?.takeIf { it.startsWith("http") }
                ?: throw IllegalStateException("123云盘直链解析失败：${resp.optString("message")}")
            val real = TokenKit.pan123RealDownloadUrl(url)
            listOf(resolveRedirect(real) ?: real)
        }

    // ---------- HTTP ----------

    /** signPath 签名：为 path 拼两个 query 参数（timeSign 与 timestamp-random-dataSign）。 */
    private fun signedUrl(pathWithQuery: String): String {
        val path = pathWithQuery.substringBefore("?")
        val ts = System.currentTimeMillis() / 1000
        val random = ((Math.random() * 1e7).toLong()).toString()
        val (timeSign, sign) = TokenKit.pan123Sign(
            path, "web", "3", ts, random, beijingYyyyMMddHHmm(),
        )
        return "$BASE$pathWithQuery&$timeSign=$sign"
    }

    /** 北京时间 yyyyMMddHHmm（签名只认东八区分钟窗）。 */
    private fun beijingYyyyMMddHHmm(): String {
        val cal = java.util.Calendar.getInstance(
            java.util.TimeZone.getTimeZone("GMT+8"),
        )
        return String.format(
            "%04d%02d%02d%02d%02d",
            cal.get(java.util.Calendar.YEAR),
            cal.get(java.util.Calendar.MONTH) + 1,
            cal.get(java.util.Calendar.DAY_OF_MONTH),
            cal.get(java.util.Calendar.HOUR_OF_DAY),
            cal.get(java.util.Calendar.MINUTE),
        )
    }

    private fun baseRequest(url: String): Request.Builder = Request.Builder()
        .url(url)
        .header("Accept", "application/json;charset=UTF-8")
        .header("User-Agent", WEB_UA)
        .header("Origin", "https://yun.123pan.com")
        .header("Referer", "https://yun.123pan.com/")
        .header("platform", "web")
        .header("app-version", "3")
        .header("LoginUuid", loginUuid())
        .header("Authorization", "Bearer ${token()}")

    private fun getJson(url: String): JSONObject {
        client.newCall(baseRequest(url).get().build()).execute().use { resp ->
            val text = resp.body?.string().orEmpty()
            if (resp.code == 401 || resp.code == 403) {
                throw IllegalStateException("123云盘登录已过期——请到「账号」页重新登录")
            }
            val json = try { JSONObject(text) } catch (_: Throwable) { JSONObject() }
            val code = json.optInt("code", -1)
            if (code == 401) {
                throw IllegalStateException("123云盘登录已过期——请到「账号」页重新登录")
            }
            if (code != 0 && code != 200) {
                throw IllegalStateException("123云盘请求失败：${json.optString("message")}")
            }
            if (!resp.isSuccessful && json.length() == 0) {
                throw IllegalStateException("123云盘 API HTTP ${resp.code}")
            }
            return json
        }
    }

    private fun postJson(url: String, body: JSONObject): JSONObject {
        val req = baseRequest(url)
            .post(body.toString().toRequestBody("application/json".toMediaType()))
            .build()
        linkClient.newCall(req).execute().use { resp ->
            val text = resp.body?.string().orEmpty()
            if (resp.code == 401 || resp.code == 403) {
                throw IllegalStateException("123云盘登录已过期——请到「账号」页重新登录")
            }
            val json = try { JSONObject(text) } catch (_: Throwable) { JSONObject() }
            val code = json.optInt("code", -1)
            if (code == 401) {
                throw IllegalStateException("123云盘登录已过期——请到「账号」页重新登录")
            }
            if (code != 0 && code != 200) {
                throw IllegalStateException("123云盘请求失败：${json.optString("message")}")
            }
            return json
        }
    }

    /** 直链 302 → CDN 真实地址（alist Link 同款：先解 params 再跟跳转）。 */
    private fun resolveRedirect(url: String): String? = try {
        linkClient.newCall(
            Request.Builder().url(url)
                .header("Referer", "https://yun.123pan.com/")
                .header("User-Agent", WEB_UA)
                .get().build()
        ).execute().use { resp ->
            when {
                resp.code == 302 -> resp.header("location")?.takeIf { it.startsWith("http") }
                resp.code < 300 -> try {
                    JSONObject(resp.body?.string().orEmpty())
                        .optJSONObject("data")?.optString("redirect_url")
                        ?.takeIf { it.startsWith("http") }
                } catch (_: Throwable) {
                    null
                }
                else -> null
            }
        }
    } catch (_: Throwable) {
        null
    }

    /** 元数据缓存未命中时的兜底：按根目录逐页找（download_info 必需字段）。 */
    private suspend fun findFileMeta(fid: String): JSONObject? = withContext(Dispatchers.IO) {
        var page = 1
        for (round in 0 until 30) {
            val raw = StringBuilder(
                "/b/api/file/list/new?driveId=0&limit=100&next=0&orderBy=file_id" +
                    "&orderDirection=desc&parentFileId=0&trashed=false&SearchData=" +
                    "&Page=$page&OnlyLookAbnormalFile=0&event=homeListFile" +
                    "&operateType=4&inDirectSpace=false"
            )
            val resp = getJson(signedUrl(raw.toString()))
            val data = resp.optJSONObject("data") ?: return@withContext null
            val items = data.optJSONArray("InfoList") ?: return@withContext null
            for (i in 0 until items.length()) {
                val o = items.optJSONObject(i) ?: continue
                if (o.optLong("FileId", -1).toString() == fid) return@withContext o
            }
            if (data.optString("Next") == "-1" || items.length() == 0) return@withContext null
            page++
        }
        null
    }

    private companion object {
        const val BASE = "https://yun.123pan.com"
        const val WEB_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"
    }
}
