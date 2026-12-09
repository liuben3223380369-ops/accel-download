package org.panboost.core.domain

/**
 * 慢链判定（纯函数，无 I/O、无状态，可单测）。
 *
 * ## 修的是什么
 *
 * v6.4.0 起用「单块吞吐 < 64KB/s → 这条直链进黑名单」。这个阈值是在
 * **低并发**（8~16 线程）时代定的：那时一个块独占整条链，块速≈链速，
 * 64KB/s 确实意味着链被限速。
 *
 * v8.1.0 起按云析模式固定高并发（UC 256、夸克最高 512），一条链同时
 * 承载上百个块，每块只能摊到「整链带宽 ÷ 并发数」。UC 总带宽 7~8MB/s
 * ÷ 256 ≈ 30KB/s/块——**这是健康的正常值**，却被旧阈值判成慢链。
 * 真机日志（日志 #35）：两条直链先后以 48KB/s、33KB/s 进黑名单，
 * 链池耗尽后速度塌到几百 KB/s，用户取消。
 *
 * 根因：把「单块吞吐」当成「整链质量」。并发越高，单块越慢，但整链
 * 吞吐未变。判据必须随**每链并发数**缩放，否则高并发必然误杀。
 *
 * ## 正确判据
 *
 * 单块的「公平份额」= 该网盘实测总带宽 ÷ 每条链的并发块数。只有明显
 * 低于公平份额（[RATIO]）才算真慢链。同时设一个绝对下限 [FLOOR_BPS]，
 * 极低并发时仍保留原来的绝对保护。
 */
object SlowLinkJudge {

    /** 单块吞吐需低于公平份额的这个比例才判慢。 */
    const val RATIO = 0.4

    /** 绝对下限：任何并发下低于 16KB/s 的单块都值得警惕。 */
    const val FLOOR_BPS = 16L * 1024

    /** 相对判据比例：候选块速 < 其他链近期中位块速的 35% 才判真慢。 */
    const val RELATIVE_RATIO = 0.35

    /** 相对判据最少样本数：其他链近期完成块不足此数时一律不判（宁可不杀）。 */
    const val MIN_SAMPLES = 4

    /**
     * v0.9 相对判据（自校准，替代按静态带宽预算的 isSlow）。
     *
     * 真机日志 #47 实锤静态预算误杀：夸克 4 链×128 块并发，实测单块
     * 29~49KB/s（聚合 25MB/s，超 20MB/s 预算），四条链全被判慢进黑
     * 名单——带宽摊薄被当成链质量差。相对判据只跟**其他链的近期块速
     * 中位数**比：大家都 40KB/s → 谁都不杀；候选 7KB/s vs 众数 40KB/s
     * → 杀。任何并发规模下自动校准，无需网盘经验带宽。
     *
     * @param blockBps 候选块实测吞吐（B/s）
     * @param otherRecentBps 其他链近期完成块吞吐样本（B/s）
     */
    fun isSlowRelative(blockBps: Long, otherRecentBps: List<Long>): Boolean {
        if (blockBps <= 0) return true
        if (otherRecentBps.size < MIN_SAMPLES) return false
        val sorted = otherRecentBps.filter { it > 0 }.sorted()
        if (sorted.isEmpty()) return false
        val median = sorted[sorted.size / 2]
        return median > 0 && blockBps < median * RELATIVE_RATIO
    }

    /**
     * 判定一条链是否真慢。
     *
     * @param blockBps 刚完成的这一块测得的吞吐（B/s）
     * @param chainBandwidthBps 该网盘实测总带宽（B/s），见 [PanBudget]
     * @param blocksPerChain 每条直链当前的并发块数 = 总并发 / 链数
     * @return true 表示应拉黑
     */
    fun isSlow(blockBps: Long, chainBandwidthBps: Long, blocksPerChain: Int): Boolean {
        if (blockBps <= 0) return true
        val n = blocksPerChain.coerceAtLeast(1)
        val fairShare = (chainBandwidthBps / n).coerceAtLeast(FLOOR_BPS)
        return blockBps < maxOf(FLOOR_BPS, (fairShare * RATIO).toLong())
    }

    /**
     * 该网盘的实测总带宽（B/s）。取自 PanBudget 的并发拐点 × 每连接经验带宽。
     * 未测过的网盘返回 0——调用方应据此跳过慢链判定（宁可不动，不误杀）。
     */
    fun chainBandwidthBps(panKey: String?): Long = when (panKey?.trim()?.lowercase()) {
        "quark" -> 20L * 1024 * 1024   // 按账号，512 条 20+MB/s
        "uc" -> 7L * 1024 * 1024        // 单 IP 7~8MB/s
        "alipan" -> 2_600L * 1024       // 单 IP 2.5~2.7MB/s
        else -> 0L
    }
}
