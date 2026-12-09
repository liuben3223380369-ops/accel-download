package org.panboost.core.network

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * 429 频控自动退避单测（v0.12）——MockWebServer 全真链路。
 */
class RiskBackoffInterceptorTest {

    private lateinit var server: MockWebServer
    private val waits = mutableListOf<Long>()
    private val logs = mutableListOf<Pair<String, String>>()

    private val log = object : RiskLog {
        override fun info(msg: String) { logs += "INFO" to msg }
        override fun warn(msg: String) { logs += "WARN" to msg }
        override fun error(msg: String) { logs += "ERROR" to msg }
    }

    private lateinit var client: OkHttpClient

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        waits.clear()
        logs.clear()
        val interceptor = RiskBackoffInterceptor(log).apply {
            baseDelayMs = 500L
            maxRetry = 2
            sleeper = { waits += it }
            jitter = { 0L }
        }
        client = OkHttpClient.Builder().addInterceptor(interceptor).build()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun get() = Request.Builder().url(server.url("/list")).build()

    @Test
    fun `retryAfter零秒时立即重试并成功`() {
        server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "0"))
        server.enqueue(MockResponse().setBody("ok"))

        client.newCall(get()).execute().use { resp ->
            assertEquals(200, resp.code)
            assertEquals("ok", resp.body!!.string())
        }
        assertEquals(2, server.requestCount)
        // Retry-After: 0 → 退避 0ms（不空等）
        assertEquals(listOf(0L), waits)
        assertTrue(logs.any { it.second.contains("频控") })
        assertTrue(logs.any { it.first == "INFO" && it.second.contains("重试成功") })
    }

    @Test
    fun `无RetryAfter时指数退避`() {
        server.enqueue(MockResponse().setResponseCode(429))
        server.enqueue(MockResponse().setBody("ok"))

        client.newCall(get()).execute().use { assertEquals(200, it.code) }
        // attempt1 = 500ms（抖动注入 0）
        assertEquals(listOf(500L), waits)
    }

    @Test
    fun `重试上限内仍429则原样返回并写ERROR日志`() {
        repeat(3) { server.enqueue(MockResponse().setResponseCode(429)) }

        client.newCall(get()).execute().use { resp ->
            assertEquals(429, resp.code)
        }
        // 初次 + 2 次重试 = 3 个请求
        assertEquals(3, server.requestCount)
        assertEquals(2, waits.size)
        // 指数：500, 1000
        assertEquals(listOf(500L, 1000L), waits)
        assertTrue(logs.any { it.first == "ERROR" && it.second.contains("仍 HTTP 429") })
    }

    @Test
    fun `POST不自动重试`() {
        server.enqueue(MockResponse().setResponseCode(429))

        val req = Request.Builder().url(server.url("/save"))
            .post(okhttp3.RequestBody.create(null, "{}")).build()
        client.newCall(req).execute().use { assertEquals(429, it.code) }
        assertEquals(1, server.requestCount)
        assertEquals(0, waits.size)
    }

    @Test
    fun `退避上限5秒封顶`() {
        val interceptor = RiskBackoffInterceptor(log).apply { jitter = { 0L } }
        // 800 << 2 = 3200（未触顶）
        assertEquals(3200L, interceptor.backoff(3))
        // 800 << 9 = 409600 → 钳到 5000（+抖动 ≤ 250）
        assertTrue(interceptor.backoff(10) <= 5250L)
    }

    @Test
    fun `RetryAfter钳制到10秒内`() {
        server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "99"))
        server.enqueue(MockResponse().setBody("ok"))

        client.newCall(get()).execute().use { assertEquals(200, it.code) }
        assertEquals(listOf(10_000L), waits)
    }
}
