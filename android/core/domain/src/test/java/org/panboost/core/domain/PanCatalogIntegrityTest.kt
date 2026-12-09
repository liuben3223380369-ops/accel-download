package org.panboost.core.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v0.3：18 家网盘目录完整性门禁。
 *
 * 一次真机翻车（只登录百度却默认请求夸克 401）暴露的不是单点
 * bug，而是"目录/能力/仓库三张表各改各的"。这里把不变式钉死：
 * 任何新网盘加进 PanCatalog 时，下列断言会自动要求它带齐
 * 登录地址、采集域、分享特征；能力表也必须落在目录内。
 */
class PanCatalogIntegrityTest {

    @Test
    fun keys_unique() {
        val keys = PanCatalog.all.map { it.key }
        assertEquals(keys.size, keys.toSet().size)
    }

    @Test
    fun everyPan_hasHttpsLoginAndHomeUrl() {
        for (pan in PanCatalog.all) {
            assertTrue("${pan.key} loginUrl", pan.loginUrl.startsWith("https://"))
            assertTrue("${pan.key} homeUrl", pan.homeUrl.startsWith("https://"))
        }
    }

    @Test
    fun everyPan_hasDomainsAndSharePatterns() {
        for (pan in PanCatalog.all) {
            assertTrue("${pan.key} domains 不能为空", pan.domains.isNotEmpty())
            assertTrue("${pan.key} sharePatterns 不能为空", pan.sharePatterns.isNotEmpty())
            pan.domains.forEach { d ->
                assertTrue("${pan.key} domain 应为小写: $d", d == d.lowercase())
            }
        }
    }

    @Test
    fun browseCapabilities_allInCatalog() {
        for (key in PanCapabilities.BROWSE) {
            assertTrue("能力表 key $key 不在 PanCatalog 中", PanCatalog.byKey(key) != null)
        }
    }

    @Test
    fun byShareUrl_recognizesEveryPanByItsOwnPattern() {
        for (pan in PanCatalog.all) {
            val sample = "https://" + pan.sharePatterns.first().removeSuffix("/")
                .let { if (it.endsWith("/")) it else "$it/" } + "sample123"
            assertEquals(
                "${pan.key} 应能按自身 sharePattern 识别",
                pan,
                PanCatalog.byShareUrl(sample),
            )
        }
    }

    @Test
    fun byKey_findsAll() {
        for (pan in PanCatalog.all) {
            assertEquals(pan, PanCatalog.byKey(pan.key))
        }
        assertEquals(null, PanCatalog.byKey("not-exist"))
    }
}
