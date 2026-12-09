package org.panboost.feature.login

import android.annotation.SuppressLint
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Login
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.panboost.core.ui.design.AppTheme
import org.panboost.core.ui.design.AppTopBar
import org.panboost.core.ui.design.BrandGradient
import org.panboost.core.ui.design.GradientHeroCard
import org.panboost.core.ui.design.Metrics
import org.panboost.core.ui.design.SoftCard

/**
 * 通用网盘登录屏 —— 卡片式重构。
 *
 * 多域合并采集 Cookie（登录页 host 优先 + PanCatalog 全域），
 * 同键以更精确域覆盖。保留全部采集逻辑，仅精致化 UI。
 */
@Composable
fun LoginScreen(
    onLoggedIn: () -> Unit,
    viewModel: LoginViewModel = hiltViewModel(),
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) { viewModel.checkExistingLogin() }
    LaunchedEffect(uiState.loggedIn) {
        if (uiState.loggedIn) onLoggedIn()
    }
    LoginScreenContent(
        panName = viewModel.pan.name,
        loginUrl = viewModel.pan.loginUrl,
        collectDomains = viewModel.pan.domains + loginHost(viewModel.pan.loginUrl),
        authKeys = viewModel.pan.authKeys,
        loading = uiState.loading,
        onCookie = viewModel::onLoginCookie,
    )
}

/** 登录页 host（夸克 = pan.quark.cn）。 */
private fun loginHost(loginUrl: String): String = try {
    android.net.Uri.parse(loginUrl).host ?: ""
} catch (_: Exception) {
    ""
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
internal fun LoginScreenContent(
    panName: String,
    loginUrl: String,
    collectDomains: List<String>,
    authKeys: List<String>,
    loading: Boolean,
    onCookie: (String) -> Unit,
) {
    Scaffold(
        topBar = { AppTopBar(title = "登录 $panName") },
        containerColor = MaterialTheme.colorScheme.background,
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
        ) {
            if (loading) {
                LinearProgressIndicator(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(Metrics.pill)),
                )
            }
            GradientHeroCard(
                title = "登录 $panName",
                subtitle = if (authKeys.isEmpty()) {
                    "在下方页面登录，保存网页 Cookie 供下载尝试"
                } else {
                    "支持验证码 / 短信 / 扫码登录，完成后点下方按钮"
                },
                icon = Icons.Filled.Login,
                gradient = BrandGradient.primary,
                modifier = Modifier.padding(horizontal = Metrics.screenPad, vertical = Metrics.gapSmall),
            )
            var webView by remember { mutableStateOf<WebView?>(null) }
            androidx.compose.material3.Surface(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(horizontal = Metrics.screenPad, vertical = Metrics.gapSmall)
                    .clip(RoundedCornerShape(Metrics.card)),
                shape = RoundedCornerShape(Metrics.card),
                color = MaterialTheme.colorScheme.surface,
                border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            ) {
                AndroidView(
                    factory = { context ->
                        WebView(context).apply {
                            settings.javaScriptEnabled = true
                            settings.domStorageEnabled = true
                            settings.userAgentString = DESKTOP_UA
                            settings.useWideViewPort = true
                            settings.loadWithOverviewMode = true
                            CookieManager.getInstance().setAcceptCookie(true)
                            webViewClient = object : WebViewClient() {
                                override fun onPageFinished(view: WebView, url: String?) {
                                    super.onPageFinished(view, url)
                                    val cookie = collectCookie(collectDomains)
                                    if (authKeys.isNotEmpty() && cookie != null &&
                                        authKeys.all { cookie.contains("$it=", ignoreCase = true) }
                                    ) {
                                        onCookie(cookie)
                                    }
                                }
                            }
                            webView = this
                            loadUrl(loginUrl)
                        }
                    },
                    modifier = Modifier.fillMaxSize(),
                )
            }
            var manualHint by remember { mutableStateOf("") }
            Button(
                onClick = {
                    val cookie = collectCookie(collectDomains)
                    val complete = cookie != null && (
                            authKeys.isEmpty() ||
                                    authKeys.all { cookie!!.contains("$it=", ignoreCase = true) }
                            )
                    if (complete) {
                        onCookie(cookie!!)
                    } else {
                        manualHint = "未检测到完整登录凭证（${authKeys.joinToString("/")}）——请先在页面完成登录再点此按钮"
                    }
                },
                shape = RoundedCornerShape(Metrics.tile),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = Metrics.screenPad, vertical = Metrics.gapSmall),
            ) {
                Text("我已完成登录")
            }
            if (manualHint.isNotEmpty()) {
                Text(
                    text = manualHint,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(horizontal = Metrics.screenPad, vertical = 4.dp),
                )
            }
        }
    }
}

/**
 * 多域 Cookie 合并采集。
 * 顺序：PanCatalog domains 先、登录页 host 最后（更精确域的值覆盖同键）。
 */
private fun collectCookie(domains: List<String>): String? {
    val cm = CookieManager.getInstance()
    val merged = linkedMapOf<String, String>()
    for (d in domains) {
        if (d.isBlank()) continue
        val raw = try {
            cm.getCookie("https://$d")
        } catch (_: Exception) {
            null
        } ?: continue
        for (kv in raw.split(";")) {
            val k = kv.substringBefore("=").trim()
            val v = kv.substringAfter("=").trim()
            if (k.isNotEmpty() && v.isNotEmpty()) merged[k] = v
        }
    }
    return if (merged.isEmpty()) null
        else merged.entries.joinToString("; ") { "${it.key}=${it.value}" }
}

private val DESKTOP_UA =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"

@Preview(showBackground = true)
@Composable
private fun LoginScreenPreview() {
    AppTheme {
        LoginScreenContent(
            panName = "夸克网盘",
            loginUrl = "https://pan.quark.cn/",
            collectDomains = listOf("quark.cn", "pan.quark.cn"),
            authKeys = listOf("__pus", "__puus"),
            loading = false,
            onCookie = {},
        )
    }
}
