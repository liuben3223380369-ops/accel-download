package org.panboost.core.network

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * CookieKit 纯函数单测（v5.4.1：JVM 直跑——testImplementation
 * org.json:json 提供 Android 外的真实实现）。
 */
class CookieKitTest {

    // ---- mergeCookie ----

    @Test
    fun mergeCookie_liveBlank_returnsSnapshot() {
        assertEquals("a=1; b=2", CookieKit.mergeCookie("", "a=1; b=2"))
    }

    @Test
    fun mergeCookie_snapshotBlank_returnsLive() {
        assertEquals("x=9", CookieKit.mergeCookie("x=9", ""))
    }

    @Test
    fun mergeCookie_liveOverridesSnapshot() {
        // live 值优先（实时罐最新登录态）
        assertEquals("a=2; b=2", CookieKit.mergeCookie("a=2", "a=1; b=2"))
    }

    @Test
    fun mergeCookie_liveAddsMissingKeys() {
        assertEquals("a=1; c=3", CookieKit.mergeCookie("c=3", "a=1"))
    }

    @Test
    fun mergeCookie_snapshotPriorityForPastedCookie() {
        // v0.3：百度粘贴 Cookie 优先于 WebView 旧值——
        // 合并时把快照放在 live 位置即可让快照覆盖同键。
        assertEquals("BDUSS=new; STOKEN=1", CookieKit.mergeCookie("BDUSS=new; STOKEN=1", "BDUSS=old"))
    }

    // ---- pairs（v0.3：粘贴 Cookie 同步 WebView） ----

    @Test
    fun pairs_splitsAndTrims() {
        assertEquals(
            listOf("BDUSS=abc", "STOKEN=xyz"),
            CookieKit.pairs(" BDUSS=abc ; STOKEN=xyz ; "),
        )
    }

    @Test
    fun pairs_ignoresBlankAndAttributeOnlySegments() {
        assertEquals(
            listOf("a=1"),
            CookieKit.pairs("a=1;; Path=/; =broken;"),
        )
    }

    @Test
    fun pairs_nullOrBlank_returnsEmpty() {
        assertEquals(emptyList<String>(), CookieKit.pairs(null))
        assertEquals(emptyList<String>(), CookieKit.pairs("   "))
    }

    // ---- sanitize（v0.5：真机 -6 粘贴垃圾清洗） ----

    @Test
    fun sanitize_stripsCookiePrefix() {
        // DevTools 整行复制请求头的典型形态
        assertEquals(
            "BDUSS=abc; STOKEN=xyz",
            CookieKit.sanitize("Cookie: BDUSS=abc; STOKEN=xyz"),
        )
    }

    @Test
    fun sanitize_stripsCaseInsensitivePrefixRepeatedly() {
        assertEquals("a=1", CookieKit.sanitize("COOKIE: cookie: a=1"))
    }

    @Test
    fun sanitize_removesNewlinesAndTabs() {
        assertEquals(
            "BDUSS=abc; STOKEN=xyz",
            CookieKit.sanitize("BDUSS=abc;\n STOKEN=xyz\r\n"),
        )
    }

    @Test
    fun sanitize_stripsSurroundingQuotes() {
        assertEquals("a=1; b=2", CookieKit.sanitize("\"a=1; b=2\""))
    }

    @Test
    fun sanitize_dropsSetCookieAttributeFragments() {
        assertEquals(
            "BDUSS=abc",
            CookieKit.sanitize("BDUSS=abc; Path=/; Domain=.baidu.com; HttpOnly; Secure; SameSite=Lax"),
        )
    }

    @Test
    fun sanitize_nullOrBlank_returnsEmpty() {
        assertEquals("", CookieKit.sanitize(null))
        assertEquals("", CookieKit.sanitize("   "))
        assertEquals("", CookieKit.sanitize("Cookie:"))
    }

    @Test
    fun sanitize_keepsValueWithEqualsSign() {
        assertEquals("k=v=w; a=1", CookieKit.sanitize("k=v=w; a=1"))
    }

    // ---- fingerprint（v0.5：日志键指纹，不落完整值） ----

    @Test
    fun fingerprint_listsKeysWithLengthAndEdgeChars() {
        val fp = CookieKit.fingerprint("BDUSS=ABCDEFGHIJKLMNOP; STOKEN=xyz")
        org.junit.Assert.assertTrue(fp.contains("BDUSS(16c ABC…NOP)"))
        org.junit.Assert.assertTrue(fp.contains("STOKEN(3c xyz…xyz)"))
    }

    @Test
    fun fingerprint_empty_returnsPlaceholder() {
        assertEquals("（空）", CookieKit.fingerprint(""))
        assertEquals("（空）", CookieKit.fingerprint(null))
        assertEquals("（空）", CookieKit.fingerprint("Path=/; HttpOnly"))
    }

    // ---- setKv ----

    @Test
    fun setKv_overridesSameKey() {
        assertEquals("__puus=new; b=2", CookieKit.setKv("__puus=old; b=2", "__puus", "new"))
    }

    @Test
    fun setKv_appendsNewKey() {
        assertEquals("a=1; k=v", CookieKit.setKv("a=1", "k", "v"))
    }

    @Test
    fun setKv_caseInsensitiveMatch() {
        assertEquals("K=v", CookieKit.setKv("k=old", "K", "v"))
    }

    @Test
    fun setKv_emptyCookie_appends() {
        assertEquals("k=v", CookieKit.setKv("", "k", "v"))
    }

    // ---- extractDownloadUrl（三形态——v5.3.1 真机实锤） ----

    @Test
    fun extract_objectArray_currentQuarkForm() {
        // 真机日志实锤形态：data=[{fid,file_name,download_url}]
        val data = JSONArray().put(
            JSONObject()
                .put("fid", "faac56")
                .put("file_name", "TikTok.apk")
                .put("download_url", "https://dl-pc.quark.cn/abc")
        )
        assertEquals(
            "https://dl-pc.quark.cn/abc",
            CookieKit.extractDownloadUrl(data),
        )
    }

    @Test
    fun extract_objectArray_multipleEntries_firstHttpWins() {
        val data = JSONArray()
            .put(JSONObject().put("fid", "1").put("file_name", "no-url"))
            .put(JSONObject().put("fid", "2").put("download_url", "https://d/2"))
        assertEquals("https://d/2", CookieKit.extractDownloadUrl(data))
    }

    @Test
    fun extract_legacyBareArray_v328Form() {
        val data = JSONArray()
            .put("fid").put("name").put("https://old/zzz").put(123)
        assertEquals("https://old/zzz", CookieKit.extractDownloadUrl(data))
    }

    @Test
    fun extract_singleObject() {
        assertEquals(
            "https://d/1",
            CookieKit.extractDownloadUrl(JSONObject().put("download_url", "https://d/1")),
        )
    }

    @Test
    fun extract_objectArray_noUrl_returnsEmpty() {
        val data = JSONArray().put(JSONObject().put("fid", "x").put("file_name", "y"))
        assertEquals("", CookieKit.extractDownloadUrl(data))
    }

    @Test
    fun extract_nullAndWrongType_returnEmpty() {
        assertEquals("", CookieKit.extractDownloadUrl(null))
        assertEquals("", CookieKit.extractDownloadUrl(42))
        assertEquals("", CookieKit.extractDownloadUrl("https://x"))
    }
}
