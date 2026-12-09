package org.panboost.core.network

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v0.4：Token 会话纯函数门禁。
 *
 * 三家网盘的令牌解析/签名全部来自开源仓库实证规格
 * （aliyundrive-webdav v1.11 / GeZi-downloader / alist-123），
 * 这里钉死行为，防止回归。
 */
class TokenKitTest {

    // ---------- JWT ----------

    /** 构造一个可重复验证的三段式 JWT（header.payload.signature）。 */
    private fun jwt(payloadJson: String): String {
        fun b64(s: String) = java.util.Base64.getUrlEncoder().withoutPadding()
            .encodeToString(s.toByteArray())
        return b64("""{"alg":"none"}""") + "." + b64(payloadJson) + ".sig"
    }

    @Test
    fun jwtPayload_decodesStandardToken() {
        val token = jwt("""{"sub":"u1","access_token":"abc"}""")
        val payload = TokenKit.jwtPayload(token)!!
        assertEquals("u1", payload.optString("sub"))
        assertEquals("abc", payload.optString("access_token"))
    }

    @Test
    fun jwtPayload_handlesUrlSafeCharsAndPadding() {
        // payload 含 url-safe base64 字符与不足 4 倍数长度
        val token = "h.eyJ1c2VyX2lkIjoxMjM0NTY3OH0.sig"
        assertEquals(12345678L, TokenKit.jwtPayload(token)!!.optLong("user_id"))
    }

    @Test
    fun jwtPayload_rejectsGarbage() {
        assertNull(TokenKit.jwtPayload(null))
        assertNull(TokenKit.jwtPayload(""))
        assertNull(TokenKit.jwtPayload("not-a-jwt"))
        assertNull(TokenKit.jwtPayload("a.###.c"))
    }

    // ---------- 阿里云盘 ----------

    @Test
    fun alipanRefreshToken_fromLocalStorageJson() {
        // alipan.com Web 端 localStorage.token：JSON 含 refresh_token
        val raw = JSONObject()
            .put("access_token", "at")
            .put("refresh_token", "rt-abc-1234567890")
            .toString()
        assertEquals("rt-abc-1234567890", TokenKit.alipanRefreshToken(raw))
    }

    @Test
    fun alipanRefreshToken_acceptsBareToken() {
        val bare = "eyJhbGciOiJSUzI1NiJ9.eyJzdWIiOiJ1MSJ9.sig-of-long-token"
        assertEquals(bare, TokenKit.alipanRefreshToken(bare))
        assertEquals(bare, TokenKit.alipanRefreshToken("\"$bare\""))
    }

    @Test
    fun alipanRefreshToken_rejectsEmpty() {
        assertNull(TokenKit.alipanRefreshToken(null))
        assertNull(TokenKit.alipanRefreshToken(""))
        assertNull(TokenKit.alipanRefreshToken("short"))
        assertNull(TokenKit.alipanRefreshToken("{\"nope\":1}"))
    }

    // ---------- 迅雷云盘 ----------

    private fun xunleiStorage(): String {
        val cred = JSONObject()
            .put("access_token", "xl-at-1234567890")
            .put("refresh_token", "xl-rt-1234567890")
            .put("sub", "u999")
        val cap = JSONObject()
            .put("token", "captcha-token-1234567890")
            .put("expires_at", 1893456000000L)
        return JSONObject()
            .put("current_sub", "u999")
            .put("credentials_${TokenKit.WEB_CLIENT_ID}@u999", cred.toString())
            .put("captcha_${TokenKit.WEB_CLIENT_ID}", cap.toString())
            .put("deviceid", "wdi10.abcdef0123456789abcdef0123456789abcdef0123456789abcdef0123456789")
            .put("cookie_deviceid", "div101.0123456789abcdef0123456789abcdef")
            .toString()
    }

    @Test
    fun xunleiCredentials_findsSubSuffixedKey() {
        val cred = TokenKit.xunleiCredentials(xunleiStorage())!!
        assertEquals("xl-at-1234567890", cred.optString("access_token"))
        assertEquals("xl-rt-1234567890", cred.optString("refresh_token"))
        assertEquals(TokenKit.WEB_CLIENT_ID, cred.optString("client_id"))
        assertEquals("captcha-token-1234567890", cred.optString("captcha"))
        assertEquals("wdi10.abcdef0123456789abcdef0123456789abcdef0123456789abcdef0123456789", cred.optString("device_id"))
        assertEquals("div101.0123456789abcdef0123456789abcdef", cred.optString("cookie_device_id"))
    }

    @Test
    fun xunleiCredentials_unwrapsNestedObjects() {
        // 值被字符串包一层的情况
        val storage = JSONObject()
            .put("credentials_other", JSONObject().put("credentials", JSONObject().put("access_token", "at-1234567890")).toString())
            .toString()
        assertEquals("at-1234567890", TokenKit.xunleiCredentials(storage)!!.optString("access_token"))
    }

    @Test
    fun xunleiCredentials_rejectsEmpty() {
        assertNull(TokenKit.xunleiCredentials(null))
        assertNull(TokenKit.xunleiCredentials("{}"))
        assertNull(TokenKit.xunleiCredentials("not json"))
    }

    @Test
    fun xunleiClientId_fallsBackToWebClientId() {
        // access_token 不是 JWT（GeZi 实证）→ aud 读不到 → 回退网页 client_id
        assertEquals(TokenKit.WEB_CLIENT_ID, TokenKit.xunleiClientId("plain-opaque-token"))
        assertEquals(
            "XW5SkOhLDjnOZP7J",
            TokenKit.xunleiClientId(jwt("""{"aud":"XW5SkOhLDjnOZP7J"}""")),
        )
    }

    // ---------- 123云盘 ----------

    @Test
    fun pan123Token_acceptsJwt() {
        val t = "eyJhbGciOiJIUzI1NiJ9.eyJpZCI6NDU2fQ.sig-0000000000"
        assertEquals(t, TokenKit.pan123Token(t))
        assertNull(TokenKit.pan123Token(null))
        assertNull(TokenKit.pan123Token("short"))
    }

    @Test
    fun pan123Sign_matchesAlistAlgorithmShape() {
        // alist signPath：timeSign = crc32(分钟窗字母映射)，dataSign = crc32(ts|rand|path|os|ver|timeSign)
        val (timeSign, sign) = TokenKit.pan123Sign(
            "/b/api/file/list/new", "web", "3",
            timestampSeconds = 1765000000L,
            random = "1234567",
            beijingTimeYyyyMMddHHmm = "202512061500",
        )
        // 分钟窗逐位经 table 映射后 CRC32——直接用同算法自验 + 格式断言
        val table = "adefghlmyijnopkqrstubcvwsz"
        val mapped = "202512061500".map { table[it - '0'] }.joinToString("")
        val crc32Of: (String) -> String = { s ->
            val crc = java.util.zip.CRC32()
            crc.update(s.toByteArray(Charsets.ISO_8859_1))
            crc.value.toString()
        }
        assertEquals(crc32Of(mapped), timeSign)
        val data = "1765000000|1234567|/b/api/file/list/new|web|3|$timeSign"
        // sign 形态：ts-random-dataSign，末段即 crc32(数据串)
        val parts = sign.split("-")
        assertEquals(3, parts.size)
        assertEquals("1765000000", parts[0])
        assertEquals("1234567", parts[1])
        assertEquals(crc32Of(data), parts[2])
    }

    @Test
    fun pan123RealDownloadUrl_unwrapsBase64Params() {
        val real = "https://download.123pan.com/xxx/file.bin?auth=1"
        val nested = "https://www.123pan.com/a/api/file/download_info?" +
                "params=" + java.util.Base64.getEncoder().encodeToString(real.toByteArray())
        assertEquals(real, TokenKit.pan123RealDownloadUrl(nested))
        assertEquals(real, TokenKit.pan123RealDownloadUrl(real))
    }

    // ---------- 解析器 ----------

    @Test
    fun xunleiKit_parseListItems_mapsKinds() {
        val items = org.json.JSONArray()
            .put(JSONObject().put("id", "f1").put("name", "a.mp4").put("kind", "drive#file").put("size", 123))
            .put(JSONObject().put("id", "d1").put("name", "dir").put("kind", "drive#folder"))
            .put(JSONObject().put("id", "x").put("name", "").put("kind", "drive#file"))
        val files = XunleiKit.parseListItems(items)
        assertEquals(2, files.size)
        assertTrue(files[0].let { !it.isDir && it.size == 123L })
        assertTrue(files[1].isDir)
    }

    @Test
    fun xunleiKit_parseMediaLink_readsMediasLinkUrl() {
        val resp = JSONObject()
            .put("web_content_link", "")
            .put(
                "medias", org.json.JSONArray().put(
                    JSONObject().put("link", JSONObject().put("url", "https://cdn.xunlei.com/f1"))
                )
            )
        assertEquals("https://cdn.xunlei.com/f1", XunleiKit.parseMediaLink(resp))
        assertNull(XunleiKit.parseMediaLink(JSONObject()))
    }

    @Test
    fun aliKit_parseListItems_mapsTypes() {
        val items = org.json.JSONArray()
            .put(JSONObject().put("file_id", "f1").put("name", "a.mp4").put("type", "file").put("size", 9))
            .put(JSONObject().put("file_id", "d1").put("name", "dir").put("type", "folder"))
        val files = AliKit.parseListItems(items)
        assertEquals(2, files.size)
        assertEquals("f1", files[0].fid)
        assertTrue(files[1].isDir)
    }

    @Test
    fun pan123Kit_parseInfoList_mapsUppercaseKeys() {
        val items = org.json.JSONArray()
            .put(
                JSONObject()
                    .put("FileId", 11).put("FileName", "a.zip").put("Size", 5)
                    .put("Type", 0).put("Etag", "e1").put("S3KeyFlag", "s1")
            )
            .put(JSONObject().put("FileId", 12).put("FileName", "dir").put("Type", 1))
        val parsed = Pan123Kit.parseInfoList(items)
        assertEquals(2, parsed.size)
        val (file1, meta1) = parsed[0]
        assertEquals("11", file1.fid)
        assertFalse(file1.isDir)
        assertEquals("e1", meta1!!.optString("Etag"))
        val (file2, meta2) = parsed[1]
        assertTrue(file2.isDir)
        assertNull(meta2)
    }
}
