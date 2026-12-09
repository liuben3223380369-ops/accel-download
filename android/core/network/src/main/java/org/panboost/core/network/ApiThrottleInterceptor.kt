package org.panboost.core.network

import okhttp3.Interceptor
import okhttp3.Response
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.random.Random

/**
 * 网盘 API 节流——per-host 最小间隔 + 随机抖动（v0.12）。
 *
 * 动机：旧实现 Dispatcher maxRequestsPerHost=1024，列目录翻页/
 * 全网盘实测可以毫秒级连发同一网盘 API——真人绝无此节奏，
 * 是最廉价的机器行为指纹（百度 -6、夸克频控都吃这一套）。
 *
 * 策略：
 * - **只节流 API/页面请求**：带 `Range` 头的分块下载请求一律
 *   直通——下载带宽是本 App 的核心价值，绝不限速
 * - per-host 最小间隔 [minIntervalMs]（默认 220ms ≈ 4.5 QPS，
 *   单网盘列表/实测体感无差异）
 * - 叠加 0~[jitterMs]ms 随机抖动：间隔不恒定，固定间隔本身
 *   也是机器特征
 * - 只在「真的等了」时写日志——正常单请求零开销零噪音
 */
@Singleton
class ApiThrottleInterceptor @Inject constructor(
    private val log: RiskLog,
) : Interceptor {

    /** 同 host 两请求最小间隔。internal 供单测注入。 */
    internal var minIntervalMs: Long = 220L

    /** 随机抖动上限。单测注入 0 以获得确定性节奏。 */
    internal var jitterMs: Long = 130L

    /** 等待实现（单测可替换）。 */
    internal var sleeper: (Long) -> Unit = { Thread.sleep(it) }

    /** 抖动实现（单测注入定值）。 */
    internal var jitter: () -> Long = { if (jitterMs <= 0) 0 else Random.nextLong(0, jitterMs + 1) }

    private val locks = ConcurrentHashMap<String, Any>()
    private val nextSlot = ConcurrentHashMap<String, Long>()

    override fun intercept(chain: Interceptor.Chain): Response {
        val req = chain.request()
        // 分块下载（媒体档）直通——绝不拖慢下载速度
        if (req.header("Range") != null) return chain.proceed(req)

        val host = req.url.host
        val lock = locks.computeIfAbsent(host) { Any() }
        var waitMs = 0L
        synchronized(lock) {
            val now = System.currentTimeMillis()
            val slot = nextSlot[host] ?: 0L
            val earliest = if (now < slot) slot else now
            nextSlot[host] = earliest + minIntervalMs + jitter()
            waitMs = earliest - now
        }
        if (waitMs > 0) {
            log.info("$host API 节流：等待 ${waitMs}ms（防高频触发风控）")
            sleeper(waitMs)
        }
        return chain.proceed(req)
    }
}
