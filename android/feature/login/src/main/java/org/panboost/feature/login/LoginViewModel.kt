package org.panboost.feature.login

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.panboost.core.domain.AccountRepository
import org.panboost.core.domain.PanCatalog
import org.panboost.core.network.CookieKit
import javax.inject.Inject

/**
 * 通用网盘登录 ViewModel（v4.3.0：v3.2.8 8 网盘登录（v0.11 只留全链路实现））。
 *
 * panKey 经路由参数注入（SavedStateHandle）；登录页 URL/Cookie
 * 采集域/特征键全部由 PanCatalog 数据驱动——新增网盘零代码。
 * WebView 侧命中特征 Cookie → 存账簿（多网盘 CookieStore）→
 * loggedIn 驱动返回账号页。
 */
@HiltViewModel
class LoginViewModel @Inject constructor(
    private val accounts: AccountRepository,
    private val appLog: org.panboost.core.logging.AppLog,
    savedStateHandle: SavedStateHandle,
) : ViewModel() {

    val panKey: String = savedStateHandle.get<String>("panKey") ?: "quark"

    val pan = PanCatalog.byKey(panKey) ?: PanCatalog.byKey("quark")!!

    private val _uiState = MutableStateFlow(
        LoginUiState(loggedIn = accounts.isVerified(panKey, accounts.getCookie(panKey)))
    )
    val uiState: StateFlow<LoginUiState> = _uiState.asStateFlow()

    /** 已有 Cookie（历史登录）直入。 */
    fun checkExistingLogin() {
        if (!_uiState.value.loggedIn && accounts.getCookie(panKey) != null) {
            _uiState.value = LoginUiState(loggedIn = true, loading = false)
        }
    }

    /** WebView 采集到的 Cookie（特征键已由页面侧校验；入库前清洗）。 */
    fun onLoginCookie(cookie: String) {
        if (_uiState.value.loggedIn) return
        // v0.14：登录入库落日志——「其他网盘不能登入」此前无任何日志可查
        appLog.info(
            "login",
            "[${pan.key}] Cookie 入库 ${cookie.length} 字（特征键 ${pan.authKeys.joinToString("/")}）",
        )
        accounts.setCookie(panKey, CookieKit.sanitize(cookie))
        _uiState.value = LoginUiState(
            loggedIn = true,
            loading = false,
            verified = accounts.isVerified(panKey, accounts.getCookie(panKey)),
        )
        appLog.info(
            "login",
            "[${pan.key}] 登录态判定：verified=${_uiState.value.verified}",
        )
    }

    /**
     * Token 型网盘采集（v0.4）：登录页扫回的 storage JSON 布局，
     * 按网盘解析出有效令牌才入库（阿里=refresh_token / 迅雷=凭证 JSON /
     * 123=authorToken JWT）。
     */
    fun onLoginToken(storageJson: String) {
        if (_uiState.value.loggedIn) return
        val token = extractToken(storageJson)
        if (token == null) {
            // v0.14：提取失败必须留痕——用户看到「没反应」，日志里得知道
            // 是 storage 扫描没拿到键还是键布局变了
            appLog.warn(
                "login",
                "[${pan.key}] Token 提取失败——storage 扫描 ${storageJson.length} 字" +
                        "（键：${storageJson.take(120)}）",
            )
            return
        }
        appLog.info("login", "[${pan.key}] Token 入库成功（${token.length} 字）")
        accounts.setToken(panKey, token)
        _uiState.value = LoginUiState(
            loggedIn = true,
            loading = false,
            verified = true,
        )
    }

    private fun extractToken(storageJson: String): String? = when (panKey) {
        "alipan" -> org.panboost.core.network.TokenKit.alipanRefreshToken(
            runCatching {
                org.json.JSONObject(storageJson).optString("token")
            }.getOrDefault(""),
        )
        "xunlei" -> org.panboost.core.network.TokenKit.xunleiCredentials(storageJson)?.toString()
        "pan123" -> org.panboost.core.network.TokenKit.pan123Token(
            runCatching {
                org.json.JSONObject(storageJson).optString("authorToken")
            }.getOrDefault(""),
        )
        else -> null
    }
}

data class LoginUiState(
    val loggedIn: Boolean = false,
    val loading: Boolean = false,
    val verified: Boolean = false,
)
