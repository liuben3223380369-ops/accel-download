package org.panboost.core.domain

/**
 * 网盘能力表（v0.3：唯一事实来源）。
 *
 * 此前"已接浏览 API 的网盘"集合在 HomeViewModel / HomeScreen
 * 三处硬编码，新增网盘漏改一处就出现"界面显示占位、ViewModel
 * 却去打另一个网盘接口"的串盘。现在能力集中在 domain 层：
 * UI 占位判断、ViewModel 请求守卫、下载守卫全部读同一张表。
 */
object PanCapabilities {

    /** 已接入原生浏览 + 下载的网盘 key（与 DriveRepositoryProvider 对齐）。 */
    val BROWSE: Set<String> = setOf(
        "quark", "uc", "tianyi", "lanzou", "baidu",
        // v0.4：Token/Cookie 会话三家
        "alipan", "xunlei", "pan123",
    )

    fun isBrowsable(panKey: String): Boolean = panKey in BROWSE
}
