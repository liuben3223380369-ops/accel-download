package org.panboost.feature.accounts

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import org.panboost.core.domain.AccountRepository
import org.panboost.core.network.BaiduDriveRepository
import org.panboost.core.network.CookieKit
import javax.inject.Inject

/**
 * 账号屏 ViewModel（v4.3.0：v3.2.8 账簿回补）。
 *
 * entries 直通车：AccountRepository.observeAll（Cookie 版本号
 * 驱动——登录/删除/粘贴即时刷新徽标）。Remove 清 Cookie；
 * SavePaste 手动粘贴 Cookie（登录失败兜底路径，v3.2.8 同款）。
 *
 * v0.5：粘贴值先清洗（剥 Cookie: 前缀/换行/引号/属性片段），
 * 百度保存后**即时实测**——键齐全≠登录有效，-6 假象当场戳穿。
 */
@HiltViewModel
class AccountsViewModel @Inject constructor(
    private val accounts: AccountRepository,
    private val baiduRepo: BaiduDriveRepository,
    private val appLog: org.panboost.core.logging.AppLog,
) : ViewModel() {

    private val _dialog = MutableStateFlow(DialogState())
    private val _snackbar = MutableStateFlow<String?>(null)

    // v0.6：实测结果（panKey → ok）。Cookie 内容变了才重测。
    private val _verifyResults = MutableStateFlow<Map<String, Boolean>>(emptyMap())
    private val probedCookie = mutableMapOf<String, String>()

    init {
        viewModelScope.launch {
            accounts.observeAll().collect { entries ->
                val entry = entries.firstOrNull { it.pan.key == "baidu" } ?: return@collect
                val cookie = accounts.getCookie("baidu").orEmpty()
                if (!entry.verified || cookie.isBlank()) {
                    _verifyResults.value = _verifyResults.value - "baidu"
                    probedCookie.remove("baidu")
                } else if (probedCookie["baidu"] != cookie) {
                    probedCookie["baidu"] = cookie
                    val r = baiduRepo.verifyCookie(cookie)
                    _verifyResults.value = _verifyResults.value + ("baidu" to r.ok)
                    if (r.ok) {
                        appLog.info("drive", "[baidu] 账号页实测：凭证有效 ✓")
                    } else {
                        appLog.warn("drive", "[baidu] 账号页实测：${r.detail}——${CookieKit.fingerprint(cookie)}")
                    }
                }
            }
        }
    }

    val uiState: StateFlow<AccountsUiState> =
        kotlinx.coroutines.flow.combine(
            accounts.observeAll(), _dialog, _snackbar, _verifyResults,
        ) { entries, dialog, snackbar, verifyResults ->
            AccountsUiState(
                entries = entries,
                pasteDialogFor = dialog.panKey,
                pasteValue = dialog.value,
                snackbar = snackbar,
                verifyResults = verifyResults,
            )
        }.stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = AccountsUiState(),
        )

    fun onIntent(intent: AccountsIntent) {
        when (intent) {
            // Login 由 UI 层直接导航（无需仓库操作）
            is AccountsIntent.Login -> Unit
            is AccountsIntent.Remove -> {
                accounts.remove(intent.panKey)
                _snackbar.value = "已删除该网盘的登录 Cookie"
            }
            is AccountsIntent.OpenPasteDialog ->
                _dialog.update { DialogState(panKey = intent.panKey) }
            AccountsIntent.ClosePasteDialog ->
                _dialog.update { DialogState() }
            is AccountsIntent.PasteValueChanged ->
                _dialog.update { it.copy(value = intent.value) }
            AccountsIntent.SavePaste -> savePaste()
            AccountsIntent.SnackbarShown -> _snackbar.value = null
        }
    }

    private fun savePaste() {
        val panKey = _dialog.value.panKey ?: return
        val value = CookieKit.sanitize(_dialog.value.value)
        if (value.isEmpty()) {
            _snackbar.value = "没有解析到有效 Cookie 键值——请粘贴 BDUSS=…; … 形态的完整串"
            return
        }
        accounts.setCookie(panKey, value)
        _dialog.update { DialogState() }
        _snackbar.value = "Cookie 已保存（登录态验证通过）".takeIf {
            accounts.isVerified(panKey, value)
        } ?: "Cookie 已保存（未验证——可尝试下载）"
        // v0.5：百度保存后即时实测（键齐全≠登录有效——真机 -6 实锤）
        if (panKey == "baidu") {
            viewModelScope.launch {
                val r = baiduRepo.verifyCookie(value)
                _snackbar.value = if (r.ok) {
                    "Cookie 已保存并实测有效 ✓"
                } else if (r.conclusive) {
                    "Cookie 已保存——但 ${r.detail}，请重新登录百度或换新 Cookie"
                } else {
                    "Cookie 已保存（${r.detail}）"
                }
            }
        }
    }

    private data class DialogState(
        val panKey: String? = null,
        val value: String = "",
    )
}
