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
 * API 节流单测（v0.12）——真实计时验证节奏，分块下载直通。
 */
class ApiThrottleInterceptorTest {

    private lateinit var server: MockWebServer
    private val logs = mutableListOf<String>()

    private val log = object : RiskLog {
        override fun info(msg: String) { logs += msg }
        override fun warn(msg: String) { logs += msg }
        override fun error(msg: String) { logs += msg }
    }

    private lateinit var client: OkHttpClient

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        logs.clear()
        val interceptor = ApiThrottleInterceptor(log).apply {
            minIntervalMs = 220L
            jitterMs = 0L
        }
        client = OkHttpClient.Builder().addInterceptor(interceptor).build()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun get(path: String = "/api") = Request.Builder().url(server.url(path)).build()

    @Test
    fun `同host连续请求被撑开到最小间隔之外`() {
        repeat(2) { server.enqueue(MockResponse().setBody("ok")) }

        val t0 = System.currentTimeMillis()
        client.newCall(get()).execute().use { assertEquals(200, it.code) }
        val t1 = System.currentTimeMillis()
        client.newCall(get()).execute().use { assertEquals(200, it.code) }
        val t2 = System.currentTimeMillis()

        // 首请求零等待；第二请求被撑开——两次合计 ≥ minInterval
        // （槽位从首请求进入拦截器时起算，完成时刻差受网络耗时影响，
        // 用总耗时段言才稳定）
        assertTrue(t1 - t0 < 220)
        assertTrue(t2 - t0 >= 220)
        assertTrue(logs.any { it.contains("节流") })
    }

    @Test
    fun `Range分块下载请求直通不限速`() {
        repeat(3) { server.enqueue(MockResponse().setBody("chunk")) }

        val t0 = System.currentTimeMillis()
        repeat(3) {
            val req = Request.Builder().url(server.url("/chunk"))
                .header("Range", "bytes=0-1023").build()
            client.newCall(req).execute().use { assertEquals(200, it.code) }
        }
        val elapsed = System.currentTimeMillis() - t0
        assertTrue("Range 请求不应被节流（实测 ${elapsed}ms）", elapsed < 200)
        assertTrue(logs.none { it.contains("节流") })
    }

    @Test
    fun `不同host互不影响`() {
        server.enqueue(MockResponse().setBody("a"))
        server.enqueue(MockResponse().setBody("b"))

        // MockWebServer url() 的 host 就是 localhost——把两个请求
        // 的 host 显式改写成不同字符串（解析都指向本机同一端口）
        val urlA = server.url("/api").newBuilder().host("127.0.0.1").build()
        val urlB = server.url("/api").newBuilder().host("localhost").build()
        val reqA = Request.Builder().url(urlA).build()
        val reqB = Request.Builder().url(urlB).build()

        val t0 = System.currentTimeMillis()
        client.newCall(reqA).execute().use { assertEquals(200, it.code) }
        client.newCall(reqB).execute().use { assertEquals(200, it.code) }
        val elapsed = System.currentTimeMillis() - t0
        assertTrue("不同 host 不应互相节流（实测 ${elapsed}ms）", elapsed < 600)
        assertTrue(logs.none { it.contains("localhost") && it.contains("节流") })
    }

    @Test
    fun `首请求零等待不写节流日志`() {
        server.enqueue(MockResponse().setBody("ok"))
        client.newCall(get()).execute().use { assertEquals(200, it.code) }
        assertTrue(logs.none { it.contains("节流") })
    }
}
