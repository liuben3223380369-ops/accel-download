package org.panboost.core.network

import android.annotation.SuppressLint
import android.content.Context
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.panboost.core.logging.AppLog
import javax.inject.Inject
import javax.inject.Singleton

/**
 * v0.9：百度 WebView 直连通道（**导航直取**——v0.8 fetch 方案修正）。
 *
 * v0.8 用离屏 WebView 加载 robots.txt 后在页面里 fetch API——真机
 * 日志实锤 evaluateJavascript 立即返回 null（页面导航/渲染器竞态，
 * fetch 上下文根本没跑起来）。
 *
 * v0.9 改为**让 WebView 直接导航到 API URL**：
 * - 请求由 Chromium 网络栈原生发出（Cookie/标头/TLS 指纹全真）
 * - API 响应（application/json）被 WebView 当文本页渲染
 * - onPageFinished 后读 `document.body.innerText` 拿回 JSON 文本
 * - 整个流程没有 fetch、没有注入 JS 的时序竞态，读空自动重试
 *
 * 线程约束：WebView 必须主线程——对外统一 withContext(Main)。
 */
@Singleton
class BaiduWebViewApi @Inject constructor(
    @ApplicationContext private val context: Context,
    private val appLog: AppLog,
) {

    private var webView: WebView? = null

    /** 导航到 url，页面加载完成后读取渲染文本（重试 3 次读空）。 */
    suspend fun getJson(url: String): String = withContext(Dispatchers.Main) {
        appLog.info("drive", "[baidu] WebView 导航直取：${url.substringBefore("?")}")
        var lastErr = "未知"
        for (attempt in 1..3) {
            if (attempt > 1) delay(600L)
            try {
                val text = loadAndRead(url)
                if (!text.isNullOrBlank()) return@withContext text
                lastErr = "页面文本为空"
            } catch (e: Exception) {
                lastErr = e.message?.take(120) ?: e.javaClass.simpleName
                if (attempt == 1) rebuild()
            }
        }
        throw IllegalStateException("WebView 导航直取失败：$lastErr")
    }

    private suspend fun loadAndRead(url: String): String? = withTimeout(30_000) {
        suspendCancellableCoroutine { cont ->
            val view = ensureWebView()
            view.webViewClient = object : WebViewClient() {
                private var finished = false
                override fun onPageFinished(v: WebView, u: String?) {
                    if (finished) return
                    finished = true
                    val redirectedAway = !u.orEmpty().startsWith("https://pan.baidu.com")
                    v.evaluateJavascript("document.body?document.body.innerText:''") { raw ->
                        val text = runCatching {
                            org.json.JSONTokener(raw).nextValue() as? String
                        }.getOrNull()
                        if (redirectedAway) {
                            // 异域重定向（登录页/验证页）——按失败交给上层重试
                            cont.resume(null, onCancellation = null)
                        } else {
                            cont.resume(text, onCancellation = null)
                        }
                    }
                }
            }
            view.loadUrl(url)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun ensureWebView(): WebView {
        webView?.let { return it }
        return WebView(context).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.userAgentString = BaiduDriveRepository.UA
            CookieManager.getInstance().setAcceptCookie(true)
        }.also { webView = it }
    }

    private fun rebuild() {
        webView?.destroy()
        webView = null
    }

    /** 释放（低内存时可选调用；不调也不泄漏——单例持有单个 WebView）。 */
    fun release() {
        rebuild()
    }
}
