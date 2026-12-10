package org.panboost.core.domain

/**
 * 在飞分片的一次采样快照（看门狗每 [ChunkPreemptor.TICK_MS] 刷新一次）。
 */
data class InflightSample(
    /** 分片标识（日志与回调用，判定逻辑不看它）。 */
    val key: String,
    /** 本片已收字节。 */
    val received: Long,
    /** 本片计划字节数。 */
    val size: Long,
    /** 本片已跑多久。 */
    val ageMs: Long,
    /** 最近一个采样周期内的瞬时速度（字节/秒）。 */
    val lastBps: Long,
    /** 本片已被抢占过几次。 */
    val preemptCount: Int,
    /** 上次被抢占的时刻（epoch ms），从未抢占过填 0。 */
    val lastPreemptAtMs: Long,
) {
    val remaining: Long get() = (size - received).coerceAtLeast(0L)
}

/**
 * 慢连接抢占的判定器（纯函数，无 I/O，可单测）。
 *
 * ## 它治的是什么
 *
 * 网盘 CDN 是**按连接**限速的，而且个别连接会落在慢节点上。GeZi 与 YunX
 * 的真机日志（70.6MB 文件）都记录了同一现象：多数连接 40~80 KB/s，
 * 少数只有 3~7 KB/s。
 *
 * 平时这无所谓——慢的只拖自己。但**收尾阶段**只剩那一两路在跑时，
 * 总速度就塌到那一路的速度，用户看到的就是"99% 卡住不动"。
 * YunX 的日志量化过：64 路里 61 路空转 37 秒，只为等最后 500KB。
 *
 * 本项目的旧做法是「整块 45 秒无有效字节就击杀」——只能救**完全卡死**的连接，
 * 救不了**持续低速**的连接：一条 5 KB/s 的连接每秒都有字节进来，
 * 45 秒看门狗永远不会触发，而一个 10MB 的块要跑 34 分钟。
 *
 * 抢占 = 主动掐断这条连接、换一条新的、从已收字节续传。语义是「换连接」
 * 而不是「失败」：不退避、不计数、不改变对外结果。
 *
 * ## 为什么阈值是「相对值」而不是固定值
 *
 * 各网盘单连接速度差一个数量级：夸克单连接几十 KB/s，迅雷更低。
 * 固定阈值要么在快的网盘上误杀、要么在慢的网盘上失效。
 * 所以取 `max(绝对下限, 本任务平均单连接速度 / 2)`：
 * 相对值适配不同 CDN 档次，绝对下限兜住「收尾只剩一两路、平均值被自己拉低」的退化。
 */
object ChunkPreemptor {

    /** 采样周期。5 秒足够平滑，又不至于让用户等太久才看到恢复。 */
    const val TICK_MS = 5_000L

    /** 判定慢连接的绝对下限：低于 12 KB/s 才算慢（正常连接 40~80 KB/s）。 */
    const val MIN_BPS = 12L * 1024

    /** 分片至少跑这么久才允许被抢占——避开建连与 TCP 慢启动爬坡期，否则会误杀刚起步的正常分片。 */
    const val MIN_AGE_MS = 15_000L

    /** 同一分片两次抢占之间的冷却期——换完连接要给新连接爬坡时间，避免反复重连。 */
    const val COOLDOWN_MS = 10_000L

    /** 剩余不足这个数就不再折腾（换连接的握手成本不划算）。 */
    const val MIN_REMAIN = 128L * 1024

    /** 单分片最多被抢占几次——全局都慢时（如整站限速）避免无意义的重连风暴。 */
    const val MAX_PER_CHUNK = 3

    /** 每轮最多抢占几路——避免同一时刻大批连接同时重建。 */
    const val MAX_PER_TICK = 2

    /** 收尾判定：在飞分片不超过这个数，就认为其余连接已无事可做。 */
    const val ENDGAME_INFLIGHT = 3

    /** v0.17：在飞达到此数且全局都慢，判定为并发摊薄（非个别慢链），跳过抢占。 */
    const val HIGH_LOAD_INFLIGHT = 8

    /** 收尾时的最小存活时间：比常规门槛短得多，但也要避开刚建连的爬坡期。 */
    const val ENDGAME_MIN_AGE_MS = 3_000L

    /** 判定阈值 = max(绝对下限, 平均单连接速度 / 2)。 */
    fun threshold(avgPerConnBps: Long): Long =
        maxOf(MIN_BPS, avgPerConnBps.coerceAtLeast(0L) / 2)

    /**
     * 挑出本轮要抢占的分片 key（按瞬时速度从慢到快，最多 [MAX_PER_TICK] 个）。
     *
     * 收尾（在飞 ≤ [ENDGAME_INFLIGHT]）时放宽「跑够久」和「剩余够多」两条门槛：
     * 此时其余连接已经没活干，再等下去毫无意义，重连握手（约 0.5s）
     * 远比让一条慢连接磨完剩余字节便宜。
     */
    fun select(
        samples: List<InflightSample>,
        avgPerConnBps: Long,
        nowMs: Long,
    ): List<String> {
        if (samples.isEmpty()) return emptyList()
        // v0.17（云析实证修正）：高并发 + 全局都慢时不抢占。
        // v0.16 的抢占风暴：512 路每路只有 7KB/s（低于绝对下限 12KB），
        // 全被判"慢连接"，每 5 秒掐断一批、重连握手 + TCP 爬坡又变慢，
        // 形成"越抢越慢"的死循环——65 秒只下 3%，日志实锤。
        // 云析的真机经验：多数连接 40~80KB/s 时抢占才有效（有快连接可作
        // 参照、慢的是个别落在慢节点的）；当"很多路在飞却全都慢"，说明
        // 是整站限速或并发摊薄。v0.18：这里不再提"降并发"——多节点分摊
        // 后单连接天然慢，正确动作是**加节点**（加直链），由
        // NodeScalingPolicy 负责；掐断重连只会更慢。限定在飞 ≥
        // HIGH_LOAD_INFLIGHT 才启用——小规模（收尾/低并发）慢链仍要抢，
        // 那是用户看到的"99% 卡住"。
        val endgame = samples.size <= ENDGAME_INFLIGHT
        if (samples.size >= HIGH_LOAD_INFLIGHT && avgPerConnBps < MIN_BPS) return emptyList()
        val floor = threshold(avgPerConnBps)
        val picked = ArrayList<String>(MAX_PER_TICK)
        for (s in samples.sortedBy { it.lastBps }) {
            if (picked.size >= MAX_PER_TICK) break
            if (s.preemptCount >= MAX_PER_CHUNK) continue
            // lastPreemptAtMs = 0 表示从未抢占：nowMs - 0 必然大于冷却期
            if (nowMs - s.lastPreemptAtMs < COOLDOWN_MS) continue
            if (endgame) {
                if (s.ageMs < ENDGAME_MIN_AGE_MS) continue
            } else {
                if (s.ageMs < MIN_AGE_MS) continue
                if (s.remaining < MIN_REMAIN) continue
            }
            if (s.lastBps >= floor) continue
            picked.add(s.key)
        }
        return picked
    }
}
