package org.panboost.core.domain

import kotlinx.coroutines.flow.Flow

/**
 * 网盘账号条目（v4.3.0 账号管理屏模型）。
 *
 * verified：Cookie 特征键全部命中，或 Token 型网盘已存 Token
 * （v0.4 起 Token 也是有效登录态）。
 */
data class AccountEntry(
    val pan: PanInfo,
    val hasCookie: Boolean,
    val verified: Boolean,
    val hasToken: Boolean = false,
)

/**
 * 账号仓库接口（v4.3.0）。
 *
 * 实现于 :core:network（CookieStore 多网盘化）。
 * observeAll：账簿流（Cookie/Token 变化驱动账号页实时刷新）。
 */
interface AccountRepository {
    fun observeAll(): Flow<List<AccountEntry>>
    fun getCookie(panKey: String): String?
    fun setCookie(panKey: String, cookie: String)
    /** localStorage Token（v0.4：阿里/123 等 Token 型网盘）。 */
    fun getToken(panKey: String): String?
    fun setToken(panKey: String, token: String)
    fun remove(panKey: String)
    /** 特征键校验（authKeys 全部命中，或 Token 型网盘已有 Token）。 */
    fun isVerified(panKey: String, cookie: String?): Boolean
}
