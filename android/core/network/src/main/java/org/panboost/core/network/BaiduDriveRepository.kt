package org.panboost.core.network

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import org.panboost.core.domain.AccountRepository
import org.panboost.core.domain.DriveFile
import org.panboost.core.domain.DriveRepository
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 百度网盘仓库（v7.2.0——OpenList baidu_youth 驱动规格：Cookie 直连）。
 *
 * 关键研究结论：OpenList 的 baidu_netdisk 走 OAuth（access_token 必须），
 * 但 baidu_youth 驱动实证了网页版 youth API 的 Cookie 直连路线：
 * - 列表：GET pan.baidu.com/youth/api/list?dir&page&num（app_id=250528
 *   web=1 clienttype=0）——标准 Cookie 会话
 * - 会话参数：GET /api/gettemplatevariable?fields=["bdstoken","uk","sk"]
 *   （Cookie 有效即返回）
 * - 直链：GET /youth/api/locatedownload?path&rand&sign&time——
 *   rand=SHA1(uk+sk+time+"0")、sign=MD5(md5_uk_fid_time)——纯本地签名
 * - 请求头：浏览器 UA + Referer pan.baidu.com/youth/pan/main + Cookie
 */
@Singleton
class BaiduDriveRepository @Inject constructor(
    private val accounts: AccountRepository,
    private val appLog: org.panboost.core.logging.AppLog,
    private val webApi: BaiduWebViewApi,
) : DriveRepository {

    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    // 会话缓存（Cookie 变化后必须失效，否则粘贴新 Cookie 仍用旧 uk/sk 签名）
    @Volatile private var uk: Long = 0
    @Volatile private var bdstoken: String = ""
    @Volatile private var sk: String = ""
    @Volatile private var sessionCookie: String = ""

    /**
     * v0.3：账号账簿快照优先，WebView 罐补缺。
     *
     * 旧实现只读 WebView CookieManager——用户从「账号」页粘贴
     * Cookie 后，账簿里已验证，百度仓库却仍读到空串，列表报
     * errno=-6。现在两条来源都读，且以用户刚保存的快照为准。
     */
    private fun cookie(): String {
        val snapshot = CookieKit.sanitize(accounts.getCookie("baidu"))
        val live = try {
            val cm = android.webkit.CookieManager.getInstance()
            listOf("https://pan.baidu.com", "https://passport.baidu.com", "https://www.baidu.com")
                .mapNotNull { cm.getCookie(it) }
                .joinToString("; ")
        } catch (_: Exception) {
            ""
        }
        return CookieKit.mergeCookie(snapshot, live)
    }

    private fun liveCookie(): String = try {
        val cm = android.webkit.CookieManager.getInstance()
        listOf("https://pan.baidu.com", "https://passport.baidu.com", "https://www.baidu.com")
            .mapNotNull { cm.getCookie(it) }.joinToString("; ")
    } catch (_: Exception) {
        ""
    }

    private fun baseHeaders(cookie: String): Request.Builder = Request.Builder()
        .header("Accept", "application/json, text/plain, */*")
        .header("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8")
        .header("User-Agent", UA)
        .header("Origin", BASE)
        .header("Referer", "$BASE/youth/pan/main#/index?category=all")
        .header("X-Requested-With", "XMLHttpRequest")
        // v0.7：百度 2023Q3 起边缘 WAF 强校验 Sec-Fetch-* 与
        // sec-ch-ua（真机实锤：Cookie 全齐仍 errno=-6）——
        // 补齐 Chromium 自动携带的全套现代标头，伪装成真浏览器
        .header("Sec-Fetch-Site", "same-origin")
        .header("Sec-Fetch-Mode", "cors")
        .header("Sec-Fetch-Dest", "empty")
        .header("sec-ch-ua", "\"Chromium\";v=\"124\", \"Google Chrome\";v=\"124\", \"Not-A.Brand\";v=\"99\"")
        .header("sec-ch-ua-mobile", "?0")
        .header("sec-ch-ua-platform", "\"Windows\"")
        .apply { if (cookie.isNotBlank()) header("Cookie", cookie) }

    private suspend fun get(path: String, query: Map<String, String>): JSONObject =
        get(path, query, cookie())

    private suspend fun get(path: String, query: Map<String, String>, ck: String): JSONObject =
        JSONObject(doGet(path, query, ck))

    private suspend fun doGet(path: String, query: Map<String, String>, ck: String): String =
        withContext(Dispatchers.IO) {
            val url = buildUrl(path, query)
            client.newCall(baseHeaders(ck).url(url).get().build()).execute().use { resp ->
                if (!resp.isSuccessful) {
                    val hint = when (resp.code) {
                        401, 403 -> "登录已过期——请到「账号」页重新登录或粘贴百度 Cookie"
                        429 -> "请求过于频繁——请稍后再试"
                        else -> "详见日志"
                    }
                    appLog.warn("drive", "[baidu] HTTP ${resp.code} $path")
                    throw IllegalStateException("百度 API HTTP ${resp.code}（$hint）")
                }
                resp.body?.string() ?: ""
            }
        }

    private fun buildUrl(path: String, query: Map<String, String>): String = buildString {
        append(BASE).append(path)
        append("?app_id=$APP_ID&clienttype=0&web=1")
        query.forEach { (k, v) -> append("&$k=").append(android.net.Uri.encode(v)) }
    }

    /**
     * v0.8：双通道 GET——OkHttp 先行（快），被百度风控拒（errno≠0 或
     * HTTP 异常）时自动切 WebView 直连（真实浏览器内核调 API，
     * Cookie/标头/TLS 指纹全原生，风控无从分辨）。
     */
    private suspend fun apiGet(path: String, query: Map<String, String>, ck: String): JSONObject {
        try {
            val root = get(path, query, ck)
            val errno = root.optInt("errno", 0)
            // v0.14：逐请求结果日志（此前只有失败才打，成功路径全盲区）
            appLog.info("net", "[baidu] GET $path → errno=$errno")
            if (errno == 0) return root
            appLog.warn("drive", "[baidu] OkHttp errno=$errno $path → 切 WebView 通道")
        } catch (e: Exception) {
            appLog.warn("drive", "[baidu] OkHttp 异常 $path → 切 WebView 通道：${e.message?.take(60)}")
        }
        val viaWebView = JSONObject(webApi.getJson(buildUrl(path, query)))
        // v0.14：WebView 通道结果同样落日志
        appLog.info(
            "net",
            "[baidu] GET $path（WebView 通道）→ errno=${viaWebView.optInt("errno", -1)}",
        )
        return viaWebView
    }

    /** 会话参数提取（bdstoken/uk/sk——Cookie 有效时返回）。 */
    private suspend fun ensureSession() {
        val currentCookie = cookie()
        if (currentCookie.isBlank()) {
            throw IllegalStateException("百度网盘未登录——请到「账号」页登录或粘贴 Cookie")
        }
        if (uk != 0L && sk.isNotEmpty() && currentCookie == sessionCookie) return
        // Cookie 已更换（重登/粘贴），旧签名参数一律作废。
        uk = 0L
        bdstoken = ""
        sk = ""
        sessionCookie = currentCookie
        val body = apiGet(
            "/api/gettemplatevariable",
            mapOf("fields" to "[\"bdstoken\",\"uk\",\"sk\"]"),
            currentCookie,
        ).toString()
        val root = JSONObject(body)
        // 双形态：records[0] 或 result
        val rec = root.optJSONArray("records")?.optJSONObject(0)
            ?: root.optJSONObject("result")
            ?: root.optJSONObject("data")
        uk = rec?.optLong("uk", 0L) ?: 0L
        bdstoken = rec?.optString("bdstoken").orEmpty()
        sk = rec?.optString("sk").orEmpty()
        if (uk == 0L || sk.isEmpty()) {
            appLog.warn("drive", "[baidu] 会话提取失败：${body.take(160)}")
            throw IllegalStateException("百度会话提取失败——登录可能已过期，请到「账号」页重新登录百度")
        }
        appLog.info("drive", "[baidu] 会话提取成功 uk=$uk")
    }

    /** -6 专异常（携带 errno/show_msg，降级梯子据此判定）。 */
    private class BaiduListException(val errno: Int, val showMsg: String) : IllegalStateException(
        "百度列表失败 errno=$errno（" + when (errno) {
            -6, 401, 403 -> showMsg.ifBlank { "登录已过期——请到「账号」页重新登录或粘贴 Cookie" }
            429 -> "请求过于频繁——请稍后再试"
            else -> showMsg.ifBlank { "详见日志" }
        } + "）",
    )

    /**
     * v0.6：BDUSS/STOKEN 聚焦体检——完整指纹日志会被 UI 截断，
     * 只盯两个关键凭证（短串不会被截断），一眼看出缺谁/值多长。
     */
    private fun authDiag(label: String, ck: String): String {
        val ps = CookieKit.pairs(ck)
        fun state(key: String): String {
            val v = ps.firstOrNull { it.substringBefore("=").trim().equals(key, true) }
                ?.substringAfter("=")?.trim().orEmpty()
            return if (v.isEmpty()) "$key=缺失" else "$key=${v.length}c(${v.take(3)}…${v.takeLast(3)})"
        }
        return "$label:${state("BDUSS")} ${state("STOKEN")}"
    }

    override suspend fun listFiles(pdirFid: String): List<DriveFile> =
        withContext(Dispatchers.IO) {
            if (cookie().isBlank()) {
                throw IllegalStateException("百度网盘未登录——请到「账号」页登录百度")
            }
            // v7.4.1：百度 list 用 dir 路径参数——Home 传 "0" 表根目录，
            // 百度根目录路径是 "/"；子目录 fid 存的是 path（见下）
            val dir = if (pdirFid == "0") "/" else pdirFid

            // v0.5：-6 自愈梯子——合并值被百度拒绝时，分别用
            // 「仅快照」「仅 WebView 实时」重试（两源同键值冲突时
            // 合并值可能恰好废掉有效的一方）；谁活下来就固化谁。
            val snapshot = CookieKit.sanitize(accounts.getCookie("baidu"))
            val live = liveCookie()
            val variants = listOf(
                "合并" to cookie(),
                "仅快照" to snapshot,
                "仅实时" to live,
            )
            var lastErr: BaiduListException? = null
            for ((label, ck) in variants) {
                if (ck.isBlank()) continue
                try {
                    val out = listViaOkHttp(dir, ck)
                    if (label != "合并") {
                        accounts.setCookie("baidu", ck)
                        appLog.info("drive", "[baidu] $label Cookie 实测有效——已固化到账簿")
                    }
                    return@withContext out
                } catch (e: BaiduListException) {
                    if (e.errno != -6) throw e
                    lastErr = e
                    appLog.warn(
                        "drive",
                        "[baidu] list errno=-6（$label 被拒，${authDiag(label, ck)}）——降级重试",
                    )
                }
            }

            // v0.8：OkHttp 梯子全灭 → WebView 直连（真实浏览器内核发请求，
            // CookieManager 罐自动带全、标头/TLS 指纹全原生——风控无从分辨）
            try {
                val out = listViaWebView(dir)
                appLog.info("drive", "[baidu] WebView 直连成功——百度风控只拒 OkHttp 层请求")
                return@withContext out
            } catch (e: BaiduListException) {
                lastErr = e
                appLog.warn("drive", "[baidu] WebView 通道也被拒 errno=${e.errno}——凭证本身无效")
            } catch (e: Exception) {
                appLog.warn("drive", "[baidu] WebView 通道异常：${e.message?.take(80)}")
            }

            // 全通道被拒——聚焦体检附进错误消息（UI 直接可见）
            val diag = "${authDiag("快照", snapshot)}；${authDiag("实时", live)}"
            appLog.warn("drive", "[baidu] 凭证体检：$diag")
            val advice = if (diag.contains("缺失")) {
                "STOKEN/BDUSS 缺失——请到「账号」页重新登录百度（登录完成后停留几秒再返回）或粘贴包含 STOKEN 的完整 Cookie"
            } else {
                // v0.10：凭证齐全仍被拒——百度风控对新账号/代理 IP 高度敏感
                "凭证齐全仍被拒——若开了 VPN/代理请先关闭后到「账号」页删除百度重新登录；新注册账号可能被百度风控限制，换老账号试试；若反复出现请导出日志反馈"
            }
            throw lastErr?.let {
                IllegalStateException("${it.message}——凭证体检：$diag。$advice")
            } ?: IllegalStateException("百度列表失败——凭证体检：$diag。$advice")
        }

    private suspend fun listViaOkHttp(dir: String, ck: String): List<DriveFile> {
        val out = ArrayList<DriveFile>()
        var page = 1
        while (true) {
            val root = get(
                "/youth/api/list",
                listQuery(dir, page),
                ck,
            )
            val errno = root.optInt("errno", -1)
            if (errno != 0) {
                val showMsg = root.optString("show_msg")
                appLog.warn("drive", "[baidu] list errno=$errno show_msg=$showMsg")
                throw BaiduListException(errno, showMsg)
            }
            if (parseListPage(root, out) < 1000) break
            page++
        }
        return out
    }

    /** v0.8：WebView 直连列表（真实浏览器内核调 API）。 */
    private suspend fun listViaWebView(dir: String): List<DriveFile> {
        val out = ArrayList<DriveFile>()
        var page = 1
        while (true) {
            val root = JSONObject(webApi.getJson(buildUrl("/youth/api/list", listQuery(dir, page))))
            val errno = root.optInt("errno", -1)
            if (errno != 0) throw BaiduListException(errno, root.optString("show_msg"))
            if (parseListPage(root, out) < 1000) break
            page++
        }
        return out
    }

    private fun listQuery(dir: String, page: Int) = mapOf(
        "dir" to dir,
        "page" to page.toString(),
        "num" to "1000",
        "order" to "name",
        "desc" to "0",
    )

    /** 解析一页 list 响应，追加到 out，返回本页条数。 */
    private fun parseListPage(root: JSONObject, out: ArrayList<DriveFile>): Int {
        val list = root.optJSONArray("list") ?: return 0
        for (i in 0 until list.length()) {
            list.optJSONObject(i)?.let { o ->
                out.add(
                    DriveFile(
                        // v7.4.1：fid 存 path（百度 dir 参数用路径，
                        // 子目录浏览传 path；下载时 filemetas 接受 path）
                        fid = o.optString("path"),
                        name = o.optString("server_filename"),
                        size = o.optLong("size"),
                        isDir = o.optInt("isdir") == 1,
                        updatedAt = "",
                    )
                )
            }
        }
        return list.length()
    }

    override suspend fun getDownloadUrl(fid: String): String =
        withContext(Dispatchers.IO) {
            ensureSession()
            // 先按 fid 查文件元数据（path/md5）——用 filemetas
            val root = apiGet(
                "/api/filemetas",
                mapOf("target" to "[\"$fid\"]", "dlink" to "1", "web" to "5"),
                cookie(),
            )
            val info = root.optJSONArray("info")?.optJSONObject(0)
            val path = info?.optString("path").orEmpty()
            val md5 = info?.optString("md5").orEmpty()
            val fsId = info?.optLong("fs_id", 0L) ?: 0L
            if (path.isEmpty() || md5.isEmpty() || fsId == 0L) {
                appLog.error("drive", "[baidu] filemetas 响应：${root.toString().take(200)}")
                throw IllegalStateException("百度文件元数据获取失败——详见日志")
            }
            // locatedownload 签名（youth 规格：本地 SHA1/MD5）
            // v7.4.1：签名用 filemetas 返回的 fs_id（fid 现在是 path）
            val now = System.currentTimeMillis().toString()
            val rand = sha1Hex("$uk$sk${now}0")
            val sign = md5Hex("${md5}_${uk}_${fsId}_$now")
            val dl = apiGet(
                "/youth/api/locatedownload",
                mapOf(
                    "devuid" to "0",
                    "dp-logid" to now,
                    "path" to path,
                    "rand" to rand,
                    "sign" to sign,
                    "time" to now,
                ),
                cookie(),
            )
            var url = dl.optString("url")
            if (url.isEmpty()) {
                appLog.error("drive", "[baidu] locatedownload 响应：${dl.toString().take(200)}")
                throw IllegalStateException("百度直链获取失败（errno=${dl.optInt("errno")}）——详见日志")
            }
            if (!url.contains("response-cache-control=")) {
                url += if (url.contains("?")) "&" else "?"
                url += "response-cache-control=private"
            }
            url
        }

    override suspend fun getDownloadUrls(fid: String, count: Int): List<String> =
        listOf(getDownloadUrl(fid))

    /**
     * v0.5：Cookie 实测验证——账号页保存后即时调一次 youth list
     * （dir=/ num=1），把「键齐全=已登录」的假象当场戳穿。
     * 返回 conclusive=false 表示本次无法下结论（如 Cookie 为空）。
     */
    suspend fun verifyCookie(cookie: String): CookieVerifyResult {
        val ck = CookieKit.sanitize(cookie)
        if (ck.isBlank()) return CookieVerifyResult(false, "没有解析到有效 Cookie 键值", true)
        return try {
            // apiGet 双通道：OkHttp 被风控拒时自动切 WebView 直连
            val root = apiGet("/youth/api/list", mapOf("dir" to "/", "page" to "1", "num" to "1"), ck)
            val errno = root.optInt("errno", -1)
            if (errno == 0) {
                CookieVerifyResult(true, "实测有效", true)
            } else {
                CookieVerifyResult(
                    false,
                    "实测无效：百度提示「${root.optString("show_msg").ifBlank { "errno=$errno" }}」",
                    true,
                )
            }
        } catch (e: Exception) {
            CookieVerifyResult(false, "实测未完成：${e.message?.take(80) ?: "网络异常"}", false)
        }
    }

    data class CookieVerifyResult(val ok: Boolean, val detail: String, val conclusive: Boolean)

    private fun sha1Hex(s: String): String =
        MessageDigest.getInstance("SHA-1").digest(s.toByteArray())
            .joinToString("") { "%02x".format(it) }

    private fun md5Hex(s: String): String =
        MessageDigest.getInstance("MD5").digest(s.toByteArray())
            .joinToString("") { "%02x".format(it) }

    // internal：BaiduWebViewApi 的离屏 WebView 用同一 UA（指纹一致）
    internal companion object {
        const val BASE = "https://pan.baidu.com"
        const val APP_ID = "250528"
        const val UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                    "(KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"
    }
}
