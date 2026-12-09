package org.panboost.core.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.panboost.core.domain.DownloadGuard.Verdict

/**
 * 响应守卫单测（v7.5.0）。
 *
 * 覆盖"脏数据写盘"的每一条现实路径：Range 被忽略、Content-Range
 * 错位、HTML 挑战页冒充二进制、直链过期、限流。
 */
class DownloadGuardTest {

    private fun obs(
        code: Int,
        contentType: String? = "application/octet-stream",
        contentRange: String? = null,
        rangeStart: Long = 0,
        rangeEnd: Long = 1023,
        cfMitigated: String? = null,
        bodyPrefix: String? = null,
        expectsText: Boolean = false,
    ) = DownloadGuard.Observation(
        code = code,
        contentType = contentType,
        contentRange = contentRange,
        contentLength = 1024,
        rangeStart = rangeStart,
        rangeEndInclusive = rangeEnd,
        cfMitigated = cfMitigated,
        bodyPrefix = bodyPrefix,
        expectsText = expectsText,
    )

    @Test
    fun `206 且 Content-Range 匹配则可信`() {
        val v = DownloadGuard.judge(
            obs(code = 206, contentRange = "bytes 0-1023/4096")
        )
        assertEquals(Verdict.OK, v)
        assertFalse(DownloadGuard.isRetryable(v))
    }

    @Test
    fun `206 但起始字节错位必须拒绝`() {
        // 请求 1024 起，服务器却给了 0 起——直接写盘会让整块错位
        val v = DownloadGuard.judge(
            obs(
                code = 206,
                contentRange = "bytes 0-1023/4096",
                rangeStart = 1024,
                rangeEnd = 2047,
            )
        )
        assertEquals(Verdict.BAD_RANGE, v)
    }

    @Test
    fun `206 但结束字节超出请求区间必须拒绝`() {
        val v = DownloadGuard.judge(
            obs(
                code = 206,
                contentRange = "bytes 0-4095/4096",
                rangeStart = 0,
                rangeEnd = 1023,
            )
        )
        assertEquals(Verdict.BAD_RANGE, v)
    }

    @Test
    fun `206 缺 Content-Range 视为不可信`() {
        assertEquals(Verdict.BAD_RANGE, DownloadGuard.judge(obs(code = 206)))
    }

    @Test
    fun `200 表示服务器忽略 Range`() {
        assertEquals(
            Verdict.RANGE_IGNORED,
            DownloadGuard.judge(obs(code = 200, contentType = "application/zip")),
        )
    }

    @Test
    fun `200 返回 HTML 挑战页必须识别为挑战而非数据`() {
        val v = DownloadGuard.judge(
            obs(
                code = 200,
                contentType = "text/html; charset=utf-8",
                bodyPrefix = "<!DOCTYPE html><html><head><title>Just a moment...</title>",
            )
        )
        assertEquals(Verdict.CHALLENGE, v)
    }

    @Test
    fun `403 无挑战特征判为直链过期`() {
        assertEquals(
            Verdict.EXPIRED,
            DownloadGuard.judge(obs(code = 403, contentType = "application/xml")),
        )
    }

    @Test
    fun `403 带 cf-mitigated 头判为挑战`() {
        val v = DownloadGuard.judge(
            obs(code = 403, cfMitigated = "challenge", contentType = "text/html")
        )
        assertEquals(Verdict.CHALLENGE, v)
    }

    @Test
    fun `421夸克系签名失效也判为直链过期`() {
        // v0.13：夸克 CDN 对 __puus 已轮换的旧直链返回 421——
        // 语义同「签名失效」，刷新直链可救，不能误判 CLIENT_ERROR
        assertEquals(
            Verdict.EXPIRED,
            DownloadGuard.judge(obs(code = 421, contentType = "text/plain")),
        )
    }

    @Test
    fun `国内 WAF 的中文拦截页也能识别`() {
        val v = DownloadGuard.judge(
            obs(
                code = 418,
                contentType = "text/html",
                bodyPrefix = "<html><body>您的请求疑似攻击行为，访问过于频繁</body></html>",
            )
        )
        assertEquals(Verdict.CHALLENGE, v)
    }

    @Test
    fun `429 与 503 归为限流`() {
        assertEquals(Verdict.RATE_LIMITED, DownloadGuard.judge(obs(code = 429)))
        assertEquals(Verdict.RATE_LIMITED, DownloadGuard.judge(obs(code = 503)))
    }

    @Test
    fun `416 归为区间越界且值得换链重试`() {
        // v7.8.0：416 不再并入 BAD_RANGE。BAD_RANGE 是"服务端回错区间"
        // （数据不可信、重试无用），416 是"服务端对象比请求区间短"
        // （对象被替换/长度过期）——换一条新签发的直链可能就对了。
        val v = DownloadGuard.judge(obs(code = 416))
        assertEquals(Verdict.RANGE_UNSATISFIABLE, v)
        assertTrue(DownloadGuard.isRetryable(v))
    }

    @Test
    fun `5xx 归为服务端错误且可重试`() {
        val v = DownloadGuard.judge(obs(code = 502))
        assertEquals(Verdict.SERVER_ERROR, v)
        assertTrue(DownloadGuard.isRetryable(v))
    }

    @Test
    fun `下载 html 文件本身不应被误判为挑战页`() {
        val v = DownloadGuard.judge(
            obs(
                code = 206,
                contentType = "text/html",
                contentRange = "bytes 0-1023/4096",
                bodyPrefix = "<!DOCTYPE html><html><body><h1>用户手册</h1></body></html>",
                expectsText = true,
            )
        )
        assertEquals(Verdict.OK, v)
    }

    @Test
    fun `Content-Range 解析兼容未知总长与非法格式`() {
        assertEquals(
            DownloadGuard.ContentRange(0, 1023, 4096),
            DownloadGuard.parseContentRange("bytes 0-1023/4096"),
        )
        assertEquals(
            DownloadGuard.ContentRange(100, 199, -1),
            DownloadGuard.parseContentRange("bytes 100-199/*"),
        )
        assertNull(DownloadGuard.parseContentRange(null))
        assertNull(DownloadGuard.parseContentRange("bytes abc/4096"))
        assertNull(DownloadGuard.parseContentRange("garbage"))
    }

    @Test
    fun `诊断语不为空`() {
        Verdict.entries.forEach { v ->
            assertTrue(DownloadGuard.describe(v).isNotBlank())
        }
    }
}
