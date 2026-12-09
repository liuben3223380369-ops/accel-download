package org.panboost.core.network

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import org.panboost.core.domain.ShareFile
import java.net.URLEncoder
import java.util.Base64
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 公开分享直链解析器（v0.3：Google Drive / Dropbox / OneDrive /
 * Box / Yandex 五家公开分享——**免登录**，纯公开 HTTP 端点）。
 *
 * 这五家的分享下载不依赖账号登录，属于真实可交付能力（区别于
 * 需 OAuth 的"浏览我的网盘"，后者另列 ROADMAP）：
 * - GDrive：公开文件 → drive.usercontent.google.com/download
 *   （confirm=t 绕过大文件确认页——gdown 同款端点）
 * - Dropbox：分享链接规范化为 ?dl=1（服务端 302 到 dl 域）
 * - OneDrive：1drv.ms / onedrive.live.com 分享 → api.onedrive.com
 *   shares/u!<base64url>/root/content（302 取预签名直链）
 * - Box：app.box.com/s/{name} → box_download_shared_file 端点
 * - Yandex：公开链接 → cloud-api.yandex.net public/resources/download
 *   （官方公开 API，无需凭证）
 *
 * 纯函数（extractId/base64UrlShare 等）拆出供 JVM 单测。
 */
@Singleton
class PublicShareResolver @Inject constructor(
    private val client: OkHttpClient,
) {

    suspend fun resolve(shareUrl: String, panKey: String): List<ShareFile> {
        val url = when (panKey) {
            "gdrive" -> {
                val id = gdriveFileId(shareUrl)
                    ?: throw IllegalArgumentException("无法从链接提取 Google Drive 文件 ID")
                ShareFile(name = "gdrive-$id.bin", size = 0L, url = gdriveDirectUrl(id))
            }
            "dropbox" -> {
                ShareFile(
                    name = dropboxFileName(shareUrl) ?: "dropbox.bin",
                    size = 0L,
                    url = dropboxDirectUrl(shareUrl),
                )
            }
            "onedrive" -> withContext(Dispatchers.IO) { resolveOneDrive(shareUrl) }
            "box" -> {
                val name = boxSharedName(shareUrl)
                    ?: throw IllegalArgumentException("无法从链接提取 Box 分享名（需 app.box.com/s/xxxx 格式）")
                ShareFile(name = "box-$name.bin", size = 0L, url = boxDirectUrl(name))
            }
            "yandex" -> withContext(Dispatchers.IO) { resolveYandex(shareUrl) }
            else -> throw IllegalArgumentException("不支持的公开分享网盘: $panKey")
        }
        return listOf(url)
    }

    // ---- OneDrive：shares u! 端点（302 → 预签名直链） ----

    private fun resolveOneDrive(shareUrl: String): ShareFile {
        val sharesUrl = "https://api.onedrive.com/v1.0/shares/" +
                "u!" + base64UrlNoPad(shareUrl.trim()) + "/root/content"
        val noRedirect = client.newBuilder().followRedirects(false).build()
        noRedirect.newCall(Request.Builder().url(sharesUrl).head().build()).execute().use { resp ->
            val location = resp.header("Location")
            if (!location.isNullOrBlank() && location.startsWith("http")) {
                return ShareFile(name = onedriveFileName(shareUrl) ?: "onedrive.bin", size = 0L, url = location)
            }
            if (resp.code == 404 || resp.code == 400) {
                throw IllegalStateException("OneDrive 分享不存在或链接已失效（HTTP ${resp.code}）")
            }
            // HEAD 不被支持时退化：直接把 shares 端点交给 Worker（跟随 302）
            return ShareFile(name = onedriveFileName(shareUrl) ?: "onedrive.bin", size = 0L, url = sharesUrl)
        }
    }

    // ---- Yandex：官方公开 API（无凭证） ----

    private fun resolveYandex(shareUrl: String): ShareFile {
        val api = "https://cloud-api.yandex.net/v1/disk/public/resources/download" +
                "?public_key=" + URLEncoder.encode(shareUrl.trim(), "UTF-8")
        client.newCall(Request.Builder().url(api).get().build()).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw IllegalStateException("Yandex 公开链接获取失败 HTTP ${resp.code}（链接可能已失效）")
            }
            val href = JSONObject(resp.body?.string() ?: "").optString("href")
            if (!href.startsWith("http")) {
                throw IllegalStateException("Yandex 未返回下载地址（链接可能不是公开分享）")
            }
            return ShareFile(name = yandexFileName(shareUrl) ?: "yandex.bin", size = 0L, url = href)
        }
    }

    companion object {
        // ---- 纯函数（JVM 可单测） ----

        /** GDrive 文件 ID：/file/d/{id}、?id={id}、/uc?id={id}、/open?id={id}。 */
        fun gdriveFileId(url: String): String? =
            Regex("""/file/d/([A-Za-z0-9_-]{10,})""").find(url)?.groupValues?.get(1)
                ?: Regex("""[?&]id=([A-Za-z0-9_-]{10,})""").find(url)?.groupValues?.get(1)

        /** GDrive 直链（confirm=t 免确认页——gdown 实证端点）。 */
        fun gdriveDirectUrl(id: String): String =
            "https://drive.usercontent.google.com/download?id=$id&export=download&confirm=t"

        /** Dropbox 直链：强制 dl=1（服务端 302 到 dl 域）。 */
        fun dropboxDirectUrl(url: String): String {
            val base = url.substringBefore("?").trimEnd('/')
            return "$base?dl=1"
        }

        /** Dropbox 文件名（URL 路径末段；无路径返回 null）。 */
        fun dropboxFileName(url: String): String? = pathLastSegment(url)

        /** Box 分享名：/s/{name}。 */
        fun boxSharedName(url: String): String? =
            Regex("""/s/([A-Za-z0-9]+)""").find(url)?.groupValues?.get(1)

        /** Box 直链端点（302 到 boxcloud CDN）。 */
        fun boxDirectUrl(sharedName: String): String =
            "https://app.box.com/index.php?rm=box_download_shared_file&shared_name=$sharedName"

        /** OneDrive shares u! 编码：base64url 去 padding。 */
        fun base64UrlNoPad(s: String): String =
            Base64.getUrlEncoder().withoutPadding().encodeToString(s.toByteArray())

        /** OneDrive 文件名（ redeem / sid 参数链接一般无文件名，尽力提取）。 */
        fun onedriveFileName(url: String): String? =
            Regex("""[?&](?:file|filename)=([^&]+)""").find(url)?.groupValues?.get(1)
                ?.let { java.net.URLDecoder.decode(it, "UTF-8") }

        /** Yandex 文件名（URL 路径末段；无路径返回 null）。 */
        fun yandexFileName(url: String): String? = pathLastSegment(url)

        /** URL 路径末段（以 / 结尾视为目录式链接，无文件名）。 */
        private fun pathLastSegment(url: String): String? = runCatching {
            val trimmed = url.trim()
            if (trimmed.endsWith("/")) return@runCatching null
            java.net.URI(trimmed).path
                ?.trimEnd('/')
                ?.substringAfterLast('/')
                ?.takeIf { it.isNotBlank() }
        }.getOrNull()
    }
}
