package org.panboost.core.domain

/**
 * 按网盘划分的**连接预算**（纯计算，无 I/O、无状态，可单测）。
 *
 * ## 为什么要按网盘分开
 *
 * 各家的服务端配额是**各自独立结算**的，而且限流维度不一样：
 *
 * | 网盘 | 限流维度 | 实测拐点 | 超了会怎样 |
 * |---|---|---|---|
 * | 夸克 | 按**账号** | 512 | 单连接摊薄，仍可用 |
 * | UC | 按**单 IP 总带宽** 7~8 MB/s | 256 | 每连接摊到 13 KB/s |
 * | 阿里云盘 | 按**单 IP** 2.5~2.7 MB/s | 64 | 已到顶，再多无收益 |
 * | 迅雷 | 按**单 IP** 封 16 条 | 16 | CDN 大面积 503 |
 *
 * 数值来自 GeZi 下载器 `PanConnBudget` 的真机实测（AGPL-3.0，仅取结论不取代码）。
 * 关键在于最后一行：迅雷**不是**"开多了变慢"，而是**开多了直接失败**——
 * 这跟"用户主权，选多少线程开多少"是两回事，属于必须夹住的服务端硬约束。
 *
 * ## 只夹有实测依据的网盘
 *
 * [forPan] 对没测过的网盘返回 [UNMEASURED]，[clamp] 原样放行——
 * 宁可不动，也不拿猜的数字去削用户的速度。
 */
object PanBudget {

    /** 没有实测数据：不设限，沿用用户选择。 */
    const val UNMEASURED = 0

    /** 夸克：按账号结算，512 条实测能跑 20+ MB/s。 */
    const val QUARK = 512

    /** UC：按单 IP 总带宽 7~8 MB/s，256 条之后每条摊薄到 13 KB/s。 */
    const val UC = 256

    /** 阿里云盘：按单 IP 2.5~2.7 MB/s，64 条已到顶。 */
    const val ALIPAN = 64

    /** 迅雷：按单 IP 封 16 条，再多 CDN 大面积 503。 */
    const val XUNLEI = 16

    /** 网盘 key → 实测并发拐点；未收录 = 没有依据，不夹。 */
    private val measured: Map<String, Int> = mapOf(
        "quark" to QUARK,
        "uc" to UC,
        "alipan" to ALIPAN,
        "xunlei" to XUNLEI,
    )

    /** 该网盘的实测并发拐点；没有数据返回 [UNMEASURED]。 */
    fun forPan(panKey: String?): Int {
        val key = panKey?.trim()?.lowercase().orEmpty()
        if (key.isEmpty()) return UNMEASURED
        return measured[key] ?: UNMEASURED
    }

    /**
     * 把用户/auto 选出的线程数夹到该网盘的实测拐点内。
     *
     * @return 实际可用并发；未收录的网盘原样返回 [requested]
     */
    fun clamp(panKey: String?, requested: Int): Int {
        val want = requested.coerceAtLeast(1)
        val cap = forPan(panKey)
        return if (cap == UNMEASURED) want else want.coerceAtMost(cap)
    }

    /** 是否因为网盘实测拐点而夹过（用于日志解释，避免"我设了 512 怎么只有 16"）。 */
    fun wasClamped(panKey: String?, requested: Int): Boolean =
        clamp(panKey, requested) < requested.coerceAtLeast(1)

    /**
     * 单任务软上限：不超过「本网盘预算 ÷ 同时在跑的任务数 × 2」。
     *
     * 乘 2 是有意的——允许单个任务高于平均份额（防大文件被摊平），
     * 但不能高到把同网盘其它任务饿死。没有实测预算的网盘不做限制。
     */
    fun softCap(panKey: String?, runningTasks: Int): Int {
        val budget = forPan(panKey)
        if (budget == UNMEASURED) return Int.MAX_VALUE
        val running = runningTasks.coerceAtLeast(1)
        val share = (budget / running).coerceAtLeast(1)
        return (share * 2).coerceAtMost(budget)
    }
}
