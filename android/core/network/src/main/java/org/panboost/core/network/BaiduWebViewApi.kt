package org.panboost.core.network

import android.annotation.SuppressLint
import android.content.Context
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.panboost.core.logging.AppLog
import javax.inject.Inject
import javax.inject.Singleton

/**
 * v0.8：百度 WebView 直连通道（离屏浏览器内核调 API）。
 *
 * 真机实锤演进：Cookie 全齐（BDUSS/STOKEN/PTOKEN）→ -6；
 * 补 Sec-Fetch 与 sec-ch-ua 全套浏览器标头 → 仍 -6。百度边缘
 * 风控对 OkHttp 层面的非浏览器请求（TLS 指纹/头序/指纹模型）
 * 一律拒绝——唯一稳定通路是让请求从**真实 WebView 文档**里发出：
 *
 * 1. 离屏 WebView 加载 pan.baidu.com 同源轻量文档（robots.txt）
 * 2. evaluateJavascript 内 fetch(url, credentials:'include')——
 *    同源 + CookieManager 罐自动带全 + 浏览器原生标头/指纹
 * 3. WAF 无从分辨（这就是浏览器）
 *
 * 线程约束：WebView 必须主线程——对外统一 withContext(Main)。
 */
@Singleton
class BaiduWebViewApi @Inject constructor(
    @ApplicationContext private val context: Context,
    private val appLog: AppLog,
) {

    private var webView: WebView? = null

    @Volatile
    private var loadedOriginOk = false

    /**
     * 同源 fetch 一个 URL，返回响应体文本。
     * 页面上下文丢失（FETCH_ERR/null）时自动重建 WebView 重试一次。
     */
    suspend fun getJson(url: String): String = withContext(Dispatchers.Main) {
        appLog.info("drive", "[baidu] WebView 通道请求：${url.substringBefore("?")}")
        fetchOnce(url)
    }

    private suspend fun fetchOnce(url: String): String {
        val view = ensureLoaded()
        val result = withTimeout(25_000) {
            suspendCancellableCoroutine { cont ->
                view.evaluateJavascript(FETCH_JS.replace(URL_PLACEHOLDER, url)) { raw ->
                    val text = runCatching {
                        org.json.JSONTokener(raw).nextValue() as? String
                    }.getOrNull()
                    cont.resume(text, onCancellation = null)
                }
            }
        }
        if (result == null || result.startsWith(FETCH_ERR) || !result.contains("\"errno\"")) {
            // 文档上下文失效（首访重定向到异域等）——重建重试一次
            appLog.warn("drive", "[baidu] WebView fetch 异常（${result?.take(60) ?: "null"}）——重建页面重试")
            rebuild()
            val view2 = ensureLoaded()
            val retry = withTimeout(25_000) {
                suspendCancellableCoroutine { cont ->
                    view2.evaluateJavascript(FETCH_JS.replace(URL_PLACEHOLDER, url)) { raw ->
                        val text = runCatching {
                            org.json.JSONTokener(raw).nextValue() as? String
                        }.getOrNull()
                        cont.resume(text, onCancellation = null)
                    }
                }
            }
            if (retry == null || retry.startsWith(FETCH_ERR)) {
                throw IllegalStateException("WebView 通道失败：${retry?.take(80) ?: "null"}")
            }
            return retry
        }
        return result
    }

    /** 确保有一个已加载 pan.baidu.com 文档的 WebView（复用实例）。 */
    private suspend fun ensureLoaded(): WebView {
        if (loadedOriginOk && webView != null) return webView!!
        return loadPage()
    }

    private suspend fun loadPage(): WebView = withContext(Dispatchers.Main) {
        val view = webView ?: createWebView().also { webView = it }
        loadedOriginOk = false
        view.loadUrl(LIGHT_DOC_URL)
        val finalUrl = withTimeout(30_000) {
            suspendCancellableCoroutine { cont ->
                view.webViewClient = object : WebViewClient() {
                    override fun onPageFinished(v: WebView, url: String?) {
                        cont.resume(url.orEmpty(), onCancellation = null)
                    }
                }
            }
        }
        loadedOriginOk = finalUrl.startsWith("https://pan.baidu.com")
        appLog.info(
            "drive",
            "[baidu] WebView 文档就绪：${finalUrl.take(60)}" +
                    if (loadedOriginOk) "" else "（⚠ 非同源——fetch 将跨域）",
        )
        view
    }

    private fun rebuild() {
        webView?.destroy()
        webView = null
        loadedOriginOk = false
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createWebView(): WebView = WebView(context).apply {
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.userAgentString = BaiduDriveRepository.UA
        CookieManager.getInstance().setAcceptCookie(true)
    }

    /** 释放（低内存时可选调用；不调也不泄漏——单例持有单个 WebView）。 */
    fun release() {
        webView?.destroy()
        webView = null
        loadedOriginOk = false
    }

    private companion object {
        // 同源轻量文档：robots.txt 极小且在 pan.baidu.com 域下——
        // fetch 以它为文档上下文即为同源请求
        const val LIGHT_DOC_URL = "https://pan.baidu.com/robots.txt"
        const val URL_PLACEHOLDER = "%URL%"
        const val FETCH_ERR = "FETCH_ERR:"
        const val FETCH_JS =
            "(async()=>{try{const r=await fetch(\"%URL%\",{credentials:'include'});" +
                    "return await r.text();}catch(e){return \"FETCH_ERR:\"+e;}})()"
    }
}
