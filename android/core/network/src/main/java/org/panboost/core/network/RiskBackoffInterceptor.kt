package org.panboost.core.network

import okhttp3.Interceptor
import okhttp3.Response
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.random.Random

/**
 * 429/503 频控自动退避（v0.12）。
 *
 * 旧行为：网盘返回 429 时只把它翻译成错误文案弹给用户——
 * 用户得手动再点一次。高频操作（列目录翻页、全网盘实测）
 * 恰是最容易触发频控的场景，全自动重试体验完全不同。
 *
 * 策略（克制优先，避免「重试风暴」反过来加深风控标记）：
 * - **只重试幂等请求**（GET/HEAD）——POST（转存/提交）绝不自动
 *   重发：非幂等，重复提交可能产生重复文件/重复扣次
 * - 优先尊重服务端 `Retry-After`（秒），钳制 0~10s
 * - 无 Retry-After 时指数退避：base × 2^(n-1)，上限 5s，
 *   再叠加 0~250ms 随机抖动（避免多请求同步重试）
 * - 最多重试 [maxRetry] 次（默认 2），仍失败则原样返回响应
 * - 每次退避写 `risk` 日志——用户导出日志即可看到风控节奏
 *
 * 退避期间不换 UA（v6.0 结论：真客户端 UA 恒定，轮换是指纹）。
 */
@Singleton
class RiskBackoffInterceptor @Inject constructor(
    private val log: RiskLog,
) : Interceptor {

    /** 首次退避基数（ms）。internal 供单测注入小值。 */
    internal var baseDelayMs: Long = 800L

    /** 最大重试次数。 */
    internal var maxRetry: Int = 2

    /** 等待实现（单测替换为记录器，避免真睡）。 */
    internal var sleeper: (Long) -> Unit = { Thread.sleep(it) }

    /** 抖动实现（单测注入定值）。 */
    internal var jitter: () -> Long = { Random.nextLong(0, 250) }

    override fun intercept(chain: Interceptor.Chain): Response {
        val req = chain.request()
        if (!idempotent(req.method)) return chain.proceed(req)

        var resp = chain.proceed(req)
        var attempt = 0
        while (resp.code in RISK_CODES && attempt < maxRetry) {
            attempt++
            val wait = retryAfterMs(resp) ?: backoff(attempt)
            log.warn(
                "HTTP ${resp.code} 频控——第 $attempt/$maxRetry 次退避 ${wait}ms 后重试 " +
                        "${req.url.host}${req.url.encodedPath.take(48)}",
            )
            resp.close()
            sleeper(wait)
            resp = chain.proceed(req)
        }
        when {
            attempt > 0 && resp.isSuccessful ->
                log.info("退避重试成功（共 $attempt 次）${req.url.host}")
            attempt >= maxRetry && resp.code in RISK_CODES ->
                log.error(
                    "退避 $attempt 次仍 HTTP ${resp.code}——${req.url.host} " +
                            "已放弃自动重试，请稍后再试",
                )
        }
        return resp
    }

    /** 服务端 Retry-After（秒）→ ms，缺失/非法返回 null；钳制 0~10s。 */
    private fun retryAfterMs(resp: Response): Long? =
        resp.header("Retry-After")?.trim()?.toLongOrNull()
            ?.coerceIn(0, 10)?.let { it * 1000 }

    /** 指数退避：base × 2^(n-1)（≤5s）+ 抖动。 */
    internal fun backoff(attempt: Int): Long =
        (baseDelayMs shl (attempt - 1)).coerceAtMost(5_000L) + jitter()

    private fun idempotent(method: String): Boolean =
        method == "GET" || method == "HEAD"

    private companion object {
        val RISK_CODES = setOf(429, 503)
    }
}
