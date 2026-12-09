package org.panboost.core.domain

/**
 * 响应守卫（v7.5.0：脏响应防护）。
 *
 * 背景：多线程分块下载最容易出的两类事故都不是"下载慢"，而是
 * **把错误内容当数据写进文件**——
 *
 * 1. 服务器忽略 Range 返回 200 全量：整份文件被塞进某个 part，
 *    合并时大小不符 → 已下 100% 却整体失败；
 * 2. CDN/WAF 返回 HTML 挑战页或 JSON 错误（HTTP 200 或 403）：
 *    几百字节的 `<html>` 被当成二进制块写盘 → 文件静默损坏。
 *
 * 本类只做一件事：给定一个响应的元信息，判定它是否**可信**。
 * 纯 Kotlin 无 Android/OkHttp 依赖，可在 JVM 单测覆盖全部分支；
 * 真正的"读前 512 字节嗅探"由调用方（Worker）完成并填入
 * [Observation.bodyPrefix]。
 */
object DownloadGuard {

    /** 判定结论。 */
    enum class Verdict {
        /** 206 且 Content-Range 与请求区间一致——可写入。 */
        OK,

        /** 200 全量：服务器忽略了 Range。 */
        RANGE_IGNORED,

        /** 206 但 Content-Range 区间与请求不符（错位写盘会毁文件）。 */
        BAD_RANGE,

        /**
         * 416：请求区间超出服务端对象范围（v7.8.0）。
         *
         * 与 [BAD_RANGE] 的区别很关键：BAD_RANGE 是"服务端回错了区间"
         * （数据不可信），416 是"服务端对象比我们要的短"（对象被替换，
         * 或 total 来自过期元数据）。前者要换链，后者要**重新解析直链
         * 拿真实长度**——混为一谈会把"文件变了"误报成"服务端不老实"。
         */
        RANGE_UNSATISFIABLE,

        /** 挑战页/WAF 拦截页（HTML/JSON 冒充数据）。 */
        CHALLENGE,

        /** 401/403/410/421：直链过期或签名失效——应刷新直链后重试。 */
        EXPIRED,

        /** 429/503：限流——退避。 */
        RATE_LIMITED,

        /** 5xx：服务端故障。 */
        SERVER_ERROR,

        /** 其它 4xx：请求本身有问题。 */
        CLIENT_ERROR,
    }

    /** 解析后的 Content-Range（end 为闭区间）。 */
    data class ContentRange(val start: Long, val endInclusive: Long, val total: Long)

    /**
     * 一次响应的可观测特征。
     *
     * @param rangeStart 本次请求的 Range 起始字节（闭区间左端）
     * @param rangeEndInclusive 本次请求的 Range 结束字节（闭区间右端）
     * @param bodyPrefix 响应体前若干字节（仅文本响应才有值，二进制为 null）
     * @param expectsText 目标文件本身是否为文本类型（下载 .html/.json
     *   时不能仅凭 Content-Type 判挑战）
     */
    data class Observation(
        val code: Int,
        val contentType: String? = null,
        val contentRange: String? = null,
        val contentLength: Long = -1L,
        val rangeStart: Long = 0L,
        val rangeEndInclusive: Long = 0L,
        val cfMitigated: String? = null,
        val server: String? = null,
        val bodyPrefix: String? = null,
        val expectsText: Boolean = false,
    )

    /** 挑战页/WAF 页的文本特征（小写比对）。 */
    private val CHALLENGE_MARKERS = listOf(
        "__cf_chl",
        "cf-challenge",
        "cf_chl_opt",
        "challenge-platform",
        "cf-browser-verification",
        "just a moment",
        "checking your browser",
        "verifying your browser",
        "enable javascript and cookies",
        "ddos protection by",
        "attention required",
        "安全验证",
        "人机验证",
        "滑动验证",
        "验证您是否是真人",
        "访问过于频繁",
        "请求疑似攻击",
    )

    /**
     * 解析 `Content-Range: bytes 0-1023/4096`。
     *
     * total 允许为 `*`（未知），此时返回 -1。格式非法返回 null——
     * 非法格式本身就是不可信信号，调用方按 BAD_RANGE 处理。
     */
    fun parseContentRange(raw: String?): ContentRange? {
        if (raw.isNullOrBlank()) return null
        val body = raw.trim().removePrefix("bytes").trim()
        val slash = body.indexOf('/')
        if (slash <= 0) return null
        val rangePart = body.substring(0, slash).trim()
        val totalPart = body.substring(slash + 1).trim()
        val dash = rangePart.indexOf('-')
        if (dash <= 0) return null
        val start = rangePart.substring(0, dash).trim().toLongOrNull() ?: return null
        val end = rangePart.substring(dash + 1).trim().toLongOrNull() ?: return null
        if (end < start) return null
        val total = totalPart.toLongOrNull() ?: -1L
        return ContentRange(start, end, total)
    }

    /** 响应体是否像挑战页/WAF 拦截页。 */
    fun looksLikeChallenge(bodyPrefix: String?): Boolean {
        if (bodyPrefix.isNullOrBlank()) return false
        val body = bodyPrefix.lowercase()
        if (CHALLENGE_MARKERS.any { body.contains(it) }) return true
        // 常见挑战页骨架：极短的 HTML 且带 meta refresh / 自动跳转脚本
        val head = body.take(600)
        return head.contains("<html") &&
            (head.contains("meta http-equiv=\"refresh\"") ||
                head.contains("location.reload") ||
                head.contains("document.cookie"))
    }

    /** 文本型 Content-Type（可能承载挑战页）。 */
    fun isTextual(contentType: String?): Boolean {
        val ct = contentType?.lowercase().orEmpty()
        return ct.contains("text/html") ||
            ct.contains("application/json") ||
            ct.contains("text/plain")
    }

    /**
     * 判定。
     *
     * 挑战页优先于状态码：WAF 拦截页的状态码毫无规律（Cloudflare 用
     * 403/503、华为云 WAF 用 418、部分国内 CDN 直接 200），**只认
     * 内容特征**才不会漏判。
     */
    fun judge(o: Observation): Verdict {
        val challenge = o.cfMitigated != null ||
            looksLikeChallenge(o.bodyPrefix) ||
            (!o.expectsText && o.bodyPrefix != null &&
                o.bodyPrefix.trimStart().startsWith("<") && isTextual(o.contentType))
        if (challenge) return Verdict.CHALLENGE

        return when {
            o.code == 206 -> {
                val cr = parseContentRange(o.contentRange) ?: return Verdict.BAD_RANGE
                if (cr.start != o.rangeStart) return Verdict.BAD_RANGE
                if (cr.endInclusive > o.rangeEndInclusive) return Verdict.BAD_RANGE
                Verdict.OK
            }

            o.code == 200 -> Verdict.RANGE_IGNORED

            // v0.13：421 Misdirected Request——夸克系 CDN 对 __puus
            // 已轮换的旧直链的真实返回码，语义同「签名失效」，刷新
            // 直链即可（归入 EXPIRED 而非 CLIENT_ERROR：换链能救）
            o.code == 401 || o.code == 403 || o.code == 410 || o.code == 421 ->
                Verdict.EXPIRED

            o.code == 429 -> Verdict.RATE_LIMITED

            o.code == 503 -> Verdict.RATE_LIMITED

            o.code == 416 -> Verdict.RANGE_UNSATISFIABLE

            o.code in 500..599 -> Verdict.SERVER_ERROR

            o.code in 400..499 -> Verdict.CLIENT_ERROR

            else -> Verdict.SERVER_ERROR
        }
    }

    /** 该结论是否值得重试（换链/退避后可能成功）。 */
    fun isRetryable(v: Verdict): Boolean = when (v) {
        Verdict.OK -> false
        Verdict.BAD_RANGE -> false
        // 416 值得重试：换一条新签发的直链后，长度信息可能就对了
        Verdict.RANGE_UNSATISFIABLE -> true
        Verdict.CLIENT_ERROR -> false
        else -> true
    }

    /** 结论的中文诊断语（日志/UI 复用，避免各处散写字串）。 */
    fun describe(v: Verdict): String = when (v) {
        Verdict.OK -> "正常分块"
        Verdict.RANGE_IGNORED -> "服务器忽略 Range（返回 200 全量）"
        Verdict.BAD_RANGE -> "Content-Range 与请求区间不符"
        Verdict.RANGE_UNSATISFIABLE -> "区间越界（416）——服务端对象比预期短"
        Verdict.CHALLENGE -> "命中验证挑战页/WAF 拦截"
        Verdict.EXPIRED -> "直链已过期或签名失效"
        Verdict.RATE_LIMITED -> "被限流（429/503）"
        Verdict.SERVER_ERROR -> "服务端错误（5xx）"
        Verdict.CLIENT_ERROR -> "请求被拒（4xx）"
    }
}
