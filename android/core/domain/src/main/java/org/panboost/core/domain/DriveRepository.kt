package org.panboost.core.domain

/**
 * 网盘仓库接口（第 4 周）。
 *
 * 实现于 :core:network（夸克 Web API + 登录 Cookie）。
 * 抛 IllegalStateException 等：调用方（ViewModel）映射为
 * 错误态展示。
 */
interface DriveRepository {
    suspend fun listFiles(pdirFid: String): List<DriveFile>
    suspend fun getDownloadUrl(fid: String): String

    /**
     * 多直链解析（v6.3.0：aria2 multi-URI 同款）——夸克 download API
     * 每次调用返回不同 CDN 节点直链；解析 [count] 条去重。
     * 非夸克网盘默认返回单条（其 download API 无节点轮换语义）。
     */
    suspend fun getDownloadUrls(fid: String, count: Int): List<String>

    /**
     * 登录态实测（v0.10）：真实调一次根目录列表（全部实现均以
     * "0" 为根目录约定）。成功 = 凭证有效；失败 = 无效，
     * detail 携带仓库给出的具体原因（含各家 API 原话）。
     * 账号页据此亮「已登录·实测✓ / 实测无效」，杜绝假登录徽标。
     */
    suspend fun verify(): VerifyResult = try {
        listFiles("0")
        VerifyResult(true, "实测有效")
    } catch (e: Exception) {
        VerifyResult(false, e.message?.take(120) ?: e.javaClass.simpleName)
    }
}

/** 实测结果（v0.10）。 */
data class VerifyResult(val ok: Boolean, val detail: String)
