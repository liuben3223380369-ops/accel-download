package org.panboost.core.domain

/**
 * 服务端 `Retry-After` 退避解析（纯函数，无 I/O、可单测）。
 *
 * ## 为什么要尊重它
 *
 * 网盘 CDN 的 429/503 常在响应头里明确告诉客户端"多久后再来"——
 * 数字秒（多数 CDN）或 HTTP 日期（RFC 7231）。无视它、用固定退避
 * 继续请求，等于在服务端已明确划线后继续越界，既进一步坐实风控画像，
 * 又浪费一次必然被拒的请求。
 *
 * aria2 的 `--retry-wait`、主流浏览器下载栈都尊重该头。本项目此前
 * 用固定 `BACKOFF_MS` 数组，未读取此头，属反风控缺口。
 *
 * ## 安全边界
 *
 * 服务端可能给出离谱的值（0 或几天）。设为 0 无意义、过大则用户
 * 等到天荒地老，因此夹到 [MIN_MS]..[MAX_MS]。解析失败返回 null，
 * 调用方回退到自己的指数退避——"额外信息，绝不因它弄挂下载"。
 */
object RetryAfter {

    const val MIN_MS = 500L
    const val MAX_MS = 30_000L

    /**
     * 解析 Retry-After 头。
     *
     * @param header 原始头值，如 "12" 或 "Wed, 21 Oct 2015 07:28:00 GMT"
     * @param nowMs 当前时间（毫秒），用于解析 HTTP 日期形式
     * @return 建议等待毫秒；无意义/解析失败返回 null
     */
    fun parse(header: String?, nowMs: Long = System.currentTimeMillis()): Long? {
        val v = header?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val seconds = v.toLongOrNull()
        val ms = if (seconds != null) {
            seconds * 1000L
        } else {
            parseHttpDate(v, nowMs) ?: return null
        }
        // 能解析出值就夹到安全区间（0/过期 → MIN，离谱大 → MAX）；
        // 只有完全解析不了（格式错）才返回 null 让调用方用本地退避。
        return ms.coerceIn(MIN_MS, MAX_MS)
    }

    /**
     * 在"服务端建议"与"本地指数退避"之间选择最终等待时间。
     *
     * 取两者较大值：服务端明确要求的等待是下限，本地退避作为保底，
     * 二者都尊重。服务端无建议时纯用本地值。
     */
    fun resolve(header: String?, localBackoffMs: Long, nowMs: Long = System.currentTimeMillis()): Long =
        maxOf(localBackoffMs, parse(header, nowMs) ?: 0L)

    /** HTTP 日期（IMF-fixdate，如 "Wed, 21 Oct 2015 07:28:00 GMT"）→ 距现在的毫秒。 */
    private fun parseHttpDate(value: String, nowMs: Long): Long? = try {
        val fmt = java.text.SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", java.util.Locale.US)
        fmt.timeZone = java.util.TimeZone.getTimeZone("GMT")
        val target = fmt.parse(value)?.time ?: return null
        (target - nowMs).coerceAtLeast(0L)
    } catch (_: Exception) {
        null
    }
}
