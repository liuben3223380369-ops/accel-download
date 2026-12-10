package org.panboost.core.domain

import java.util.concurrent.atomic.AtomicLong

/**
 * 下载吞吐计量器：按实际读取字节累计，按采样间隔计算速度。
 *
 * 累计值只增不减，分片完成、换连接或从在飞表移除都不会让下一周期
 * 吞吐被误算为零。多个下载 worker 可并发调用 [addBytes]，采样由看门狗
 * 单线程调用。
 */
class TransferRateMeter(startedAtMs: Long = System.currentTimeMillis()) {
    private val transferredBytes = AtomicLong(0L)
    private var lastSampleAtMs = startedAtMs
    private var lastSampleBytes = 0L

    fun addBytes(count: Long) {
        if (count > 0) transferredBytes.addAndGet(count)
    }

    fun totalBytes(): Long = transferredBytes.get()

    @Synchronized
    fun sample(nowMs: Long): Long {
        val total = transferredBytes.get()
        val elapsedMs = (nowMs - lastSampleAtMs).coerceAtLeast(1L)
        val delta = (total - lastSampleBytes).coerceAtLeast(0L)
        lastSampleAtMs = nowMs
        lastSampleBytes = total
        return delta * 1000L / elapsedMs
    }
}
