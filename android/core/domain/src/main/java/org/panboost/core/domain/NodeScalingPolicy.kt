package org.panboost.core.domain

import kotlin.math.max
import kotlin.math.min

/**
 * 节点扩容策略（v0.18）——**并行度的真正瓶颈是 CDN 节点数，不是连接数**。
 *
 * ## 为什么要有这个类
 *
 * 真机日志（v0.16/v0.17）反复出现同一个现象：
 * 512 并发、每连接 7~10 KB/s、总速 1.1 MB/s。看上去是"并发不够"，
 * 但对照 [CYQawa/YunX] 云析的同一网盘（32 并发、单连接 40~80 KB/s、
 * 总速稳定 MB 级）就能看出问题不在连接数：
 *
 * - 夸克/UC 的 `file/download` API **每次调用返回不同 CDN 节点**直链；
 * - 客户端过去把直链数硬编码为 **4**（`MULTI_URL_MAX`）；
 * - 512 条连接平均摊到 4 个节点上 = **每节点 128 条**，单节点被严重
 *   过度订阅，每条连接只剩 7~10 KB/s；
 * - 也就是说，**总吞吐 ≈ 节点数 × 单节点吞吐**，瓶颈是那 4 个节点，
 *   加连接数只是在同一个节点内互相抢带宽。
 *
 * 所以提速的正路是**开更多独立 CDN 节点**（总吞吐 = N × 单节点吞吐），
 * 而不是加连接、更不是降并发（降并发只会让单连接变快，总速不变）。
 *
 * ## 策略
 *
 * - **目标节点数** = 并发上限 ÷ 每节点目标连接数（[NODES_PER_NODE_TARGET]，
 *   默认 32——云析实证每节点 32 条时单连接仍有 40~80 KB/s，健康区）；
 * - 上限 [MAX_NODES]：再多也没有意义，且每个新节点都要调一次 download API，
 *   调用太密会撞风控；
 * - **扩容节奏**由 [expandIntervalMs] / [expandBatch] 控制——宁可慢一点
 *   铺开，也不要对同一账号的 API 连发；
 * - 该网盘不提供多节点（百度/阿里/蓝奏等 `getDownloadUrls` 只返回 1 条）
 *   时，[expandable] 为 false，扩链一次拿不到新链就停手，不再无谓调用 API。
 */
object NodeScalingPolicy {

    /**
     * 每个 CDN 节点的"健康并发"——超过后单连接速度开始明显摊薄。
     *
     * 云析真机：单节点 32 条连接时单连接 40~80 KB/s；本项目 v0.16 的
     * 128 条/节点只有 7~10 KB/s。
     */
    const val NODES_PER_NODE_TARGET = 32

    /** 节点数上限（再多的 download API 调用收益递减且撞风控）。 */
    const val MAX_NODES = 32

    /** 单次扩容最多新增几条直链（一次 API 调用拿多条，省请求数）。 */
    const val EXPAND_BATCH = 4

    /** 两次扩容之间的最小间隔——防止对同一账号的 API 连发。 */
    const val EXPAND_INTERVAL_MS = 5_000L

    /**
     * 目标节点数：并发上限摊到每节点 [NODES_PER_NODE_TARGET] 条连接。
     *
     * @param concurrencyLimit 并发上限（用户选择 / auto 探针值）
     * @return 期望的 CDN 节点数，钳在 1..[MAX_NODES]
     */
    fun targetNodes(concurrencyLimit: Int): Int {
        val limit = concurrencyLimit.coerceAtLeast(1)
        val byTarget = (limit + NODES_PER_NODE_TARGET - 1) / NODES_PER_NODE_TARGET
        return byTarget.coerceIn(1, MAX_NODES)
    }

    /**
     * 本轮应该新增几条直链。
     *
     * @param currentNodes 当前已持有的节点数
     * @param targetNodes 目标节点数
     * @param lastExpandAt 上次扩容时刻（毫秒）；未扩过传 [Long.MIN_VALUE]
     * @param nowMs 当前时刻（毫秒）
     * @param expandable 该网盘是否支持多节点（false 直接返回 0）
     * @return 应新增的条数（0 = 本轮不扩）
     */
    fun planExpansion(
        currentNodes: Int,
        targetNodes: Int,
        lastExpandAt: Long,
        nowMs: Long,
        expandable: Boolean,
    ): Int {
        if (!expandable) return 0
        if (currentNodes >= targetNodes) return 0
        // 扩容节奏：距上次扩容不足间隔就不动
        if (lastExpandAt != Long.MIN_VALUE && nowMs - lastExpandAt < EXPAND_INTERVAL_MS) {
            return 0
        }
        val need = targetNodes - currentNodes
        return min(need, EXPAND_BATCH)
    }

    /**
     * 该网盘是否可能提供多个独立 CDN 节点。
     *
     * 只有夸克/UC 的 `file/download` 每次调用返回不同节点；其余网盘
     * `getDownloadUrls` 只返回 1 条，对它们扩链毫无意义。
     */
    fun supportsMultiNode(panKey: String?): Boolean =
        when (panKey?.trim()?.lowercase()) {
            "quark", "uc" -> true
            else -> false
        }

    /**
     * 单节点可承载的连接数（用于日志解释）。
     */
    fun connectionsPerNode(concurrencyLimit: Int, nodes: Int): Int {
        val n = max(1, nodes)
        return (concurrencyLimit.coerceAtLeast(1) + n - 1) / n
    }
}
