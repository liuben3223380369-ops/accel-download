package org.panboost.core.network

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.panboost.core.domain.AccountEntry
import org.panboost.core.domain.AccountRepository
import org.panboost.core.domain.PanCatalog
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 多网盘 Cookie 存储（v4.3.0：v3.2.8 多网盘账簿原生重建）。
 *
 * SharedPreferences 单文件多 key（pan_key → cookie 串）；
 * 版本号自增触发 StateFlow 重发——账号页/登录屏实时刷新。
 * 夸克旧字段（v4.0~v4.2 单网盘时代）自动迁移到新 key。
 */
@Singleton
class MultiPanCookieStore @Inject constructor(
    @ApplicationContext context: Context,
) : AccountRepository {

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _version = MutableStateFlow(0)
    val version: StateFlow<Int> = _version.asStateFlow()

    init {
        // v4.2 迁移：旧单网盘字段 quark → cookies:quark
        val legacy = prefs.getString("quark", null)
        if (legacy != null) {
            prefs.edit()
                .putString(cookieKey("quark"), legacy)
                .remove("quark")
                .apply()
            syncWebView("quark", legacy)
        }
    }

    override fun observeAll(): kotlinx.coroutines.flow.Flow<List<AccountEntry>> =
        _version.map {
            PanCatalog.all.map { pan ->
                val cookie = getCookie(pan.key)
                AccountEntry(
                    pan = pan,
                    hasCookie = cookie != null,
                    verified = isVerified(pan.key, cookie),
                    hasToken = getToken(pan.key) != null,
                )
            }
        }

    override fun getCookie(panKey: String): String? =
        prefs.getString(cookieKey(panKey), null)

    override fun setCookie(panKey: String, cookie: String) {
        prefs.edit().putString(cookieKey(panKey), cookie).apply()
        // v0.3：粘贴/登录得到的 Cookie 同步注入 WebView 罐——否则
        // 百度等直接读 WebView 的仓库会拿到空串（账号页已登录、
        // 网盘页却 401 的根因）。
        syncWebView(panKey, cookie)
        _version.value += 1
    }

    override fun getToken(panKey: String): String? =
        prefs.getString(tokenKey(panKey), null)?.takeIf { it.isNotBlank() }
            ?: prefs.getString(cookieKey(panKey), null)   // 兼容旧存法
                ?.takeIf { PanCatalog.byKey(panKey)?.tokenKeys?.isNotEmpty() == true && it.isNotBlank() }
                ?: extractTokenFromCookie(panKey)

    override fun setToken(panKey: String, token: String) {
        prefs.edit().putString(tokenKey(panKey), token).apply()
        _version.value += 1
    }

    /** 旧存法兼容：Token 型网盘曾把 Token 存进 Cookie 字段。 */
    private fun extractTokenFromCookie(panKey: String): String? {
        val keys = PanCatalog.byKey(panKey)?.tokenKeys ?: return null
        if (keys.isEmpty()) return null
        val cookie = prefs.getString(cookieKey(panKey), null) ?: return null
        for (k in keys) {
            val re = Regex("""(?:^|;\s*)$k=([^;]+)""")
            val m = re.find(cookie) ?: continue
            val v = m.groupValues[1].trim()
            if (v.isNotEmpty()) return v
        }
        return null
    }

    override fun remove(panKey: String) {
        prefs.edit().remove(cookieKey(panKey)).remove(tokenKey(panKey)).apply()
        clearWebView(panKey)
        _version.value += 1
    }

    override fun isVerified(panKey: String, cookie: String?): Boolean {
        val pan = PanCatalog.byKey(panKey) ?: return false
        // v0.4：Token 型网盘——有 Token 即视为已登录
        if (pan.tokenKeys.isNotEmpty() && !getToken(panKey).isNullOrBlank()) return true
        val keys = pan.authKeys
        if (keys.isEmpty() || cookie.isNullOrEmpty()) return false
        return keys.all { cookie.contains("$it=", ignoreCase = true) }
    }

    /**
     * 快照 → WebView CookieManager。
     *
     * 必须在主线程调用 CookieManager；保存动作可能来自 OkHttp
     * 后台线程的 Set-Cookie 续期，因此统一 post 到主线程。
     */
    private fun syncWebView(panKey: String, cookie: String) {
        val pan = PanCatalog.byKey(panKey) ?: return
        val pairs = CookieKit.pairs(cookie)
        if (pairs.isEmpty()) return
        mainThread {
            try {
                val cm = CookieManager.getInstance()
                cm.setAcceptCookie(true)
                for (url in panCookieUrls(pan)) {
                    for (pair in pairs) {
                        cm.setCookie(url, "$pair; Path=/")
                    }
                }
                cm.flush()
            } catch (_: Throwable) {
                // WebView 未初始化时忽略；网络层仍可用快照直接发请求。
            }
        }
    }

    /** 删除账号时清掉对应域的 WebView Cookie，避免"删了还能用"。 */
    private fun clearWebView(panKey: String) {
        val pan = PanCatalog.byKey(panKey) ?: return
        mainThread {
            try {
                val cm = CookieManager.getInstance()
                for (url in panCookieUrls(pan)) {
                    cm.getCookie(url).orEmpty().split(";").map { it.trim() }
                        .filter { it.contains("=") }
                        .forEach { pair ->
                            val key = pair.substringBefore("=").trim()
                            if (key.isNotEmpty()) cm.setCookie(url, "$key=; Max-Age=0; Path=/")
                        }
                }
                cm.flush()
            } catch (_: Throwable) {
            }
        }
    }

    private fun panCookieUrls(pan: org.panboost.core.domain.PanInfo): List<String> {
        val loginHost = runCatching {
            java.net.URI(pan.loginUrl).host.orEmpty()
        }.getOrDefault("")
        return (pan.domains + loginHost)
            .filter { it.isNotBlank() }
            .distinct()
            .map { "https://$it" }
    }

    private fun mainThread(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            Handler(Looper.getMainLooper()).post(block)
        }
    }

    private fun cookieKey(panKey: String) = "cookies:$panKey"

    private fun tokenKey(panKey: String) = "token:$panKey"

    private companion object {
        const val PREFS_NAME = "panboost_cookies"
    }
}
