package org.panboost.core.network

import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response

/**
 * 拟人化请求头（v5.1.0 起；v7.5.0 按请求类型分档）。
 *
 * 关键认知（v7.5.0 修正）：浏览器对不同类型请求发的头**不是同一套**。
 * 旧实现给所有请求都套 `Accept: text/html...` + `Sec-Fetch-Dest: document`
 * ——对分块下载（Range）来说这是明显异常的组合：真实浏览器取媒体/
 * 文件时发的是 `Accept: *` + `Sec-Fetch-Dest: empty` + `no-cors`。
 * 一个"文档导航"语义的请求却带 Range 头，恰恰是脚本特征。
 *
 * 因此按请求分两档：
 * - **文档档**（无 Range：登录页/列表 API）：text/html 系列 + navigate
 * - **媒体档**（有 Range：分块下载）：* / * + empty + no-cors + Priority
 *
 * 固定不动的部分：
 * - `Accept-Encoding: identity`：Range 分段必须禁用透明压缩，否则
 *   Content-Length 与解压后字节错位会写坏文件（v3.2.8 实锤）
 * - UA 恒定不轮换：OpenList / quark-auto-save 双实锤，真客户端 UA
 *   恒定，轮换恰是机器人指纹
 */
class PersonaInterceptor : Interceptor {

    override fun intercept(chain: Interceptor.Chain): Response {
        val req = chain.request()
        val ua = req.header("User-Agent") ?: DEFAULT_UA
        val persona = Persona.of(ua)
        val isRange = req.header("Range") != null

        val builder = req.newBuilder()
            .header("Accept-Encoding", "identity")

        if (isRange) {
            // 媒体档：与浏览器取媒体块/下载器行为一致
            builder.header("Accept", "*/*")
            builder.header("Accept-Language", ACCEPT_LANGUAGE)
            if (persona.chrome) {
                builder.header("Sec-Fetch-Dest", "empty")
                    .header("Sec-Fetch-Mode", "no-cors")
                    .header("Sec-Fetch-Site", secFetchSite(req))
                    .header("Priority", "u=1, i")
                persona.clientHints().forEach { (k, v) -> builder.header(k, v) }
            }
        } else {
            // 文档档：与浏览器地址栏导航一致
            builder.header("Accept", ACCEPT_DOCUMENT)
            builder.header("Accept-Language", ACCEPT_LANGUAGE)
            builder.header("Upgrade-Insecure-Requests", "1")
            if (persona.chrome) {
                builder.header("Sec-Fetch-Dest", "document")
                    .header("Sec-Fetch-Mode", "navigate")
                    .header("Sec-Fetch-Site", secFetchSite(req))
                    .header("Sec-Fetch-User", "?1")
                persona.clientHints().forEach { (k, v) -> builder.header(k, v) }
            }
        }
        return chain.proceed(builder.build())
    }

    /**
     * 从 UA 反推请求方画像（v7.6.0）。
     *
     * 旧实现把 client hints **写死**成
     * `sec-ch-ua: "124"...` + `?0` + `"Windows"`，与 UA 无关。一旦 UA
     * 换成移动端（或任何非 124/Windows 的组合），请求就变成
     * "UA 说 Android、提示头说 Windows 桌面"——风控侧一个字段比对
     * 就能判死。UA-CH 的设计前提就是**必须与 UA 一致**。
     */
    private data class Persona(
        val chrome: Boolean,
        val major: String,
        val mobile: Boolean,
        val platform: String,
    ) {
        fun clientHints(): Map<String, String> = mapOf(
            "sec-ch-ua" to
                "\"Chromium\";v=\"$major\", \"Google Chrome\";v=\"$major\", " +
                "\"Not-A.Brand\";v=\"99\"",
            "sec-ch-ua-mobile" to if (mobile) "?1" else "?0",
            "sec-ch-ua-platform" to "\"$platform\"",
        )

        companion object {
            private val CHROME_VER = Regex("Chrome/(\\d+)")

            fun of(ua: String): Persona {
                val major = CHROME_VER.find(ua)?.groupValues?.getOrNull(1) ?: "124"
                val mobile = ua.contains("Mobile", true) || ua.contains("Android", true)
                val platform = when {
                    ua.contains("Android", true) -> "Android"
                    ua.contains("iPhone", true) || ua.contains("iPad", true) -> "iOS"
                    ua.contains("Windows", true) -> "Windows"
                    ua.contains("Macintosh", true) -> "macOS"
                    ua.contains("Linux", true) -> "Linux"
                    else -> "Android"
                }
                return Persona(
                    chrome = CHROME_UA.containsMatchIn(ua),
                    major = major,
                    mobile = mobile,
                    platform = platform,
                )
            }
        }
    }

    /**
     * Sec-Fetch-Site 的真实语义：同源 / 同站 / 跨站 / 无来源。
     *
     * 旧实现恒写 cross-site——直链域名与 Referer 同站时这是错的，
     * 而"跨站带凭证请求"恰好是风控最容易盯的一档。
     */
    private fun secFetchSite(req: Request): String {
        val referer = req.header("Referer") ?: return "none"
        val refHost = runCatching { java.net.URI(referer).host.orEmpty() }.getOrDefault("")
        val host = req.url.host
        if (refHost.isEmpty()) return "none"
        if (refHost.equals(host, ignoreCase = true)) return "same-origin"
        if (registrable(refHost) == registrable(host)) return "same-site"
        return "cross-site"
    }

    /** 粗粒度可注册域（够用即可：取末两段，兼容 com.cn 这类三段后缀）。 */
    private fun registrable(host: String): String {
        val parts = host.lowercase().split('.')
        if (parts.size <= 2) return host.lowercase()
        val lastTwo = parts.takeLast(2).joinToString(".")
        val cnSuffix = setOf("com.cn", "net.cn", "org.cn", "gov.cn")
        return if (lastTwo in cnSuffix && parts.size >= 3) {
            parts.takeLast(3).joinToString(".")
        } else {
            lastTwo
        }
    }

    /** Chrome 客户端提示（UA-CH）——真机 Chrome 必带，缺失反而是特征。 */

    companion object {
        private const val DEFAULT_UA =
            "Mozilla/5.0 (Linux; Android 14; Pixel 7) AppleWebKit/537.36 " +
                    "(KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"
        private const val ACCEPT_DOCUMENT =
            "text/html,application/xhtml+xml,application/xml;q=0.9," +
                    "image/avif,image/webp,image/apng,*/*;q=0.8"
        private const val ACCEPT_LANGUAGE = "zh-CN,zh;q=0.9,en;q=0.8"
        private val CHROME_UA = Regex("Chrome/|Chromium/|Edg/", RegexOption.IGNORE_CASE)

        /**
         * v6.0.0：UA 轮换已移除——OpenList(25217★)/quark-auto-save(3072★)
         * 双实锤：真客户端 UA 恒定，轮换恰是机器人指纹（风控信号）。
         * 退避重试不再换 UA（靠并发收缩+等待解除风控）。
         */
    }
}
