package org.panboost.core.network

import javax.inject.Inject
import javax.inject.Singleton

/**
 * 蓝奏 acw_sc__v2 挑战答案的进程级会话（v0.12）。
 *
 * v0.11 的缺陷：LanzouDriveRepository 与 LanzouShareResolver 各自
 * 持有独立的 acwCookie 字段——主页仓库刚解算完挑战，分享解析器
 * 又被挑战一轮（反过来亦然），同一答案被重复解算；且各自只重试
 * 一轮，遇到「挑战后仍挑战」（服务器连续发挑战页）直接失败。
 *
 * v0.12：答案集中到本会话——任一处解算成功，全进程复用；
 * 解算轮次上限（MAX_ROUNDS）由调用方循环控制，连续超限即作废
 * 缓存（服务器可能已轮换密钥/强制重新挑战）。
 */
@Singleton
class AcwSession @Inject constructor(
    private val log: RiskLog,
) {
    @Volatile
    private var cookie: String = ""

    /** 当前答案（无解算过/已作废返回空串）。 */
    fun current(): String = cookie

    /** 是否已有可用答案。 */
    fun has(): Boolean = cookie.isNotBlank()

    /** 解算新一轮挑战并缓存（挑战页 arg1 每次可能不同，覆盖即可）。 */
    fun update(arg1: String) {
        val answer = AcwScV2.solve(arg1)
        cookie = answer
        log.info("[lanzou] acw_sc__v2 挑战——已解算（答案 ${answer.take(6)}…，本轮次缓存复用）")
    }

    /** 作废缓存——下次请求从头挑战（连续多轮未通过时调用）。 */
    fun invalidate() {
        if (cookie.isNotBlank()) {
            log.warn("[lanzou] acw_sc__v2 答案作废——后续请求将重新挑战")
        }
        cookie = ""
    }
}
