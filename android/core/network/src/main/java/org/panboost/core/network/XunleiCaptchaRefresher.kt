package org.panboost.core.network

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.suspendCancellableCoroutine
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume

/**
 * 迅雷网页 captcha 续签器（v0.4）。
 *
 * 机制与 GeZi 下载器 XunleiCaptchaFetcher 实证一致：迅雷网页每次打开
 * 都会在 localStorage 写一枚新鲜的 captcha_<clientId>（token +
 * expires_at），与设备号成对签发。App 与登录 WebView 共用同一套
 * WebView 存储 profile，因此开一个离屏 WebView 加载 pan.xunlei.com，
 * 稍等网页自己签发，再 JS 读出即可。
 */
interface XunleiCaptchaProvider {
    /** @return JSON 串 {captcha, captcha_expires_at, device_id, current_sub}，失败 null */
    suspend fun refresh(clientId: String): String?
}

@Singleton
class XunleiCaptchaRefresher @Inject constructor(
    @ApplicationContext private val context: Context,
) : XunleiCaptchaProvider {

    /**
     * 打开离屏 WebView 抓新 captcha。
     *
     * @return JSON 串 {captcha, expires_at, device_id, client_id}，失败 null
     */
    @SuppressLint("SetJavaScriptEnabled")
    override suspend fun refresh(clientId: String): String? = suspendCancellableCoroutine { cont ->
        val main = Handler(Looper.getMainLooper())
        if (Looper.myLooper() == Looper.getMainLooper()) {
            start(clientId, cont, main)
        } else {
            main.post { start(clientId, cont, main) }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun start(
        clientId: String,
        cont: CancellableContinuation<String?>,
        main: Handler,
    ) {
        if (cont.isCancelled) return
        var webView: WebView? = null
        var finished = false
        val keys = listOf(
            "captcha_$clientId",
            "captcha_${TokenKit.WEB_CLIENT_ID}",
        )
        // JS：读 localStorage/sessionStorage 的 captcha_*、deviceid 与凭证键
        val script = """
            (function(){
              function pick(s,k){try{return window[s].getItem(k);}catch(e){return null;}}
              var out={};
              var keys=${keys.joinToString(",", "[", "]") { "\"$it\"" }};
              for(var i=0;i<keys.length;i++){
                var v=pick('localStorage',keys[i])||pick('sessionStorage',keys[i]);
                if(v){out[keys[i]]=v;break;}
              }
              try{out.deviceid=localStorage.getItem('deviceid')||sessionStorage.getItem('deviceid')||'';}catch(e){}
              try{out.current_sub=localStorage.getItem('current_sub')||'';}catch(e){}
              return JSON.stringify(out);
            })()
        """.trimIndent()

        fun cleanup() {
            finished = true
            webView?.destroy()
            webView = null
        }

        try {
            webView = WebView(context).apply {
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                settings.userAgentString = DESKTOP_UA
                CookieManager.getInstance().setAcceptCookie(true)
                webViewClient = object : WebViewClient() {
                    override fun onPageFinished(view: WebView, url: String?) {
                        if (finished) return
                        // 轮询读 captcha（网页签发有延迟，最长 ~25s——GeZi 同款）
                        var attempts = 0
                        fun poll() {
                            if (finished) return
                            attempts++
                            if (attempts > 36) {
                                cleanup()
                                if (cont.isActive) cont.resume(null)
                                return
                            }
                            view.evaluateJavascript(script) { result ->
                                if (finished) return@evaluateJavascript
                                val payload = result?.trim()?.trim('"')
                                    ?.replace("\\\"", "\"")?.replace("\\\\", "\\")
                                if (!payload.isNullOrEmpty() && payload.contains("captcha_")) {
                                    try {
                                        val obj = org.json.JSONObject(payload)
                                        var cap = ""
                                        var exp = 0L
                                        for (k in keys) {
                                            val v = obj.optString(k)
                                            if (v.isEmpty()) continue
                                            val o = org.json.JSONObject(v)
                                            val t = o.optString("token")
                                            if (t.length >= 16) {
                                                cap = t
                                                exp = o.optLong("expires_at", 0L)
                                                break
                                            }
                                        }
                                        if (cap.isNotEmpty()) {
                                            val json = org.json.JSONObject()
                                                .put("captcha", cap)
                                                .put("captcha_expires_at", exp)
                                                .put("device_id", obj.optString("deviceid"))
                                                .put("current_sub", obj.optString("current_sub"))
                                            cleanup()
                                            if (cont.isActive) cont.resume(json.toString())
                                            return@evaluateJavascript
                                        }
                                    } catch (_: Throwable) {
                                    }
                                }
                                main.postDelayed({ poll() }, 700)
                            }
                        }
                        poll()
                    }
                }
                loadUrl("https://pan.xunlei.com/")
            }
            // 超时兜底：30s 还没拿到就放弃（不挂死协程）
            main.postDelayed({
                if (!finished) {
                    cleanup()
                    if (cont.isActive) cont.resume(null)
                }
            }, 30_000)
        } catch (e: Throwable) {
            if (!finished) {
                finished = true
                if (cont.isActive) cont.resume(null)
            }
        }
    }

    private companion object {
        const val DESKTOP_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    }
}
