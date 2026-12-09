package org.panboost.core.domain

import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/**
 * 分片内容自校验（v8.3.0，纯逻辑、可单测；借鉴云析 DownloadManager）。
 *
 * ## 解决什么
 *
 * PanBoost 此前只校验分片**长度**，不校验**内容**。以下损坏查不出来：
 * - CDN 偶发返回错位区间但长度恰好对（Content-Range 校验之外的漏网）
 * - 磁盘写入损坏（FUSE / MediaProvider 偶发写坏）
 * - 旧分片残留与新计划块边界错位、长度巧合相等
 *
 * 做法不需要外部预期哈希（网盘直链拿不到 md5/sha）：
 * **下载时**边写边算每个分片的 SHA-256 记下来；**装配时**重算该分片摘要，
 * 两者对不上即判定内容级损坏、拒绝装配。这是"自己的数据自己校验"，
 * 能抓住所有"写入后到装配前内容被改动/错位"的情况。
 *
 * ## 设计约束（云析的教训）
 *
 * 校验只是"额外保险"，绝不能把正常下载弄挂——因此：
 * - 摘要计算异常时该片跳过校验（[verify] 对缺失记录返回 true）
 * - 只活在内存里、随任务结束清理（不落盘、不随重启恢复）
 * - ConcurrentHashMap 支持多 worker 并发写不同块
 */
class PartDigests {

    private val live = ConcurrentHashMap<Int, MessageDigest>()
    private val expected = ConcurrentHashMap<Int, String>()

    /** 开始/取回某块的摘要累加器。 */
    private fun digestOf(index: Int): MessageDigest =
        live.computeIfAbsent(index) { MessageDigest.getInstance(ALGORITHM) }

    /** 下载时喂入写入的字节。 */
    fun update(index: Int, data: ByteArray, len: Int) {
        if (len <= 0) return
        runCatching { digestOf(index).update(data, 0, len) }
    }

    /** 下载完成时结算该片摘要并记入 expected；返回十六进制串。 */
    fun finish(index: Int): String? = runCatching {
        val hex = toHex(digestOf(index).digest())
        expected[index] = hex
        live.remove(index)
        hex
    }.getOrNull()

    /** 该片是否有校验记录（装配时据此决定是否校验）。 */
    fun has(index: Int): Boolean = expected.containsKey(index)

    /** 取该片下载时记录的摘要十六进制串；无记录返回 null。 */
    fun expectedHex(index: Int): String? = expected[index]

    /** 创建流式摘要累加器（装配时边读边算，避免整块读入内存）。 */
    fun newAccumulator(): MessageDigest = MessageDigest.getInstance(ALGORITHM)

    /** 流式摘要结果与记录比对。 */
    fun matches(index: Int, accumulator: MessageDigest): Boolean {
        val exp = expected[index] ?: return true
        return runCatching { toHex(accumulator.digest()) == exp }.getOrDefault(true)
    }

    /**
     * 装配时校验：对给定的分片字节重算摘要，与下载时记录比对。
     * 无记录（该片跳过校验）返回 true——保险不能弄挂正常下载。
     */
    fun verify(index: Int, data: ByteArray, len: Int = data.size): Boolean {
        val exp = expected[index] ?: return true
        val actual = runCatching {
            val md = MessageDigest.getInstance(ALGORITHM)
            md.update(data, 0, len)
            toHex(md.digest())
        }.getOrNull() ?: return true // 摘要计算异常 → 跳过，不弄挂
        return exp == actual
    }

    /** 任务结束清理（成功、失败、取消都要调）。 */
    fun clear() {
        live.clear()
        expected.clear()
    }

    companion object {
        private const val ALGORITHM = "SHA-256"

        private fun toHex(bytes: ByteArray): String =
            bytes.joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }
}
