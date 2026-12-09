package org.panboost.core.data

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import org.panboost.core.domain.AccountRepository
import org.panboost.core.domain.PanInfo
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 下载请求的实时 Cookie 供给（v7.6.0）。
 *
 * ## 为什么必须有这一层
 *
 * 网盘直链是**签名 URL**，签名材料里含 Cookie 中的会话令牌。夸克系的
 * 关键字段是 `__puus`——它会被服务端**周期性轮换**（OpenList 上游
 * 2026-10 的提交标题就是 "quark: Refresh __puus cookie periodically to
 * keep download signature valid"）。一旦轮换，**之前签发的所有直链
 * 同时失效**，不管 URL 里的 `e=` 过期时间还有多久。
 *
 * 旧实现的致命链：
 * 1. `doWork()` 开头取一次 Cookie 快照，之后全程不变；
 * 2. 直链 403 → `LinkPool.refresh()` 回网盘重解析 → 用**新 Cookie**
 *    签出**新直链**；
 * 3. 但下载请求仍带**旧 Cookie 快照** → 新直链立即再次 403；
 * 4. 于是"刷新 2 次仍无效"，整块失败。
 *
 * 也就是说：**只刷新 URL 不刷新 Cookie 等于没刷新**。
 *
 * ## 设计
 *
 * - 每次取 Cookie 先看 TTL 缓存（默认 [TTL_MS]），避免 1024 个 worker
 *   每秒都去 binder 打 CookieManager；
 * - `LinkPool` 刷新直链时调 [invalidate] 强制立即重读——新 URL 必须
 *   配新 Cookie 一起用；
 * - 读取范围是该网盘**全部域 + 登录页 host** 的 WebView 罐，再与
 *   持久化快照合并（快照兜底：WebView 被系统清理后仍可用）。
 */
@Singleton
class LiveCookieProvider @Inject constructor(
    @ApplicationContext private val context: Context,
    private val accounts: AccountRepository,
) {

    private val lock = Any()
    private var cachedPan = ""
    private var cachedAt = 0L
    private var cachedValue = ""

    /**
     * 取该网盘当前 Cookie 头值（`k=v; k2=v2`）。
     *
     * @param force true 时跳过 TTL 缓存（直链刷新后调用）
     */
    fun cookieFor(pan: PanInfo?, force: Boolean = false): String {
        if (pan == null) return ""
        val now = System.currentTimeMillis()
        synchronized(lock) {
            if (!force && pan.key == cachedPan && now - cachedAt < TTL_MS) {
                return cachedValue
            }
            val fresh = read(pan)
            // 读不到（WebView 罐空）时保留上一次的有效值，别把任务打回空 Cookie
            val value = fresh.ifBlank { cachedValue }
            cachedPan = pan.key
            cachedAt = now
            cachedValue = value
            return value
        }
    }

    /** 直链刷新后调用：下一块请求必须用新 Cookie。 */
    fun invalidate() {
        synchronized(lock) { cachedAt = 0L }
    }

    private fun read(pan: PanInfo): String {
        val snapshot = runCatching { accounts.getCookie(pan.key) }.getOrNull().orEmpty()
        val live = runCatching {
            val cm = android.webkit.CookieManager.getInstance()
            val hosts = (
                pan.domains + pan.loginUrl
                    .removePrefix("https://").removePrefix("http://")
                    .substringBefore("/")
                ).filter { it.isNotBlank() }.distinct()
            val kv = linkedMapOf<String, String>()
            // 快照先入（低优先），实时罐后入覆盖
            parseInto(kv, snapshot)
            for (h in hosts) {
                val raw = runCatching { cm.getCookie("https://$h") }.getOrNull() ?: continue
                parseInto(kv, raw)
            }
            kv.entries.joinToString("; ") { "${it.key}=${it.value}" }
        }.getOrDefault("")
        return live.ifBlank { snapshot }
    }

    /**
     * 解析 `k=v; k2=v2` 入 map（后写覆盖）。
     *
     * 同名键保留**最后一次**写入：hosts 列表里登录页 host 在最后，
     * 它的值是最新的会话令牌。
     */
    private fun parseInto(into: MutableMap<String, String>, raw: String) {
        for (part in raw.split(";")) {
            val k = part.substringBefore("=").trim()
            val v = part.substringAfter("=", "").trim()
            if (k.isNotEmpty() && v.isNotEmpty()) into[k] = v
        }
    }

    companion object {
        /**
         * 缓存有效期。
         *
         * 30s 的取舍：`__puus` 轮换是分钟级事件，30s 内用同一份 Cookie
         * 完全安全；而 1024 个 worker × 每块一次 binder 调用会被 TTL
         * 摊薄到每秒几十次，代价可忽略。
         */
        const val TTL_MS = 30_000L
    }
}
