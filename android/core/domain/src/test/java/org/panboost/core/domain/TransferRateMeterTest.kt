package org.panboost.core.domain

import org.junit.Assert.assertEquals
import org.junit.Test

class TransferRateMeterTest {

    @Test
    fun `按采样周期实际新增字节计算吞吐`() {
        val meter = TransferRateMeter(startedAtMs = 0L)

        meter.addBytes(5L * 1024 * 1024)

        assertEquals(1024L * 1024, meter.sample(5_000L))
        assertEquals(5L * 1024 * 1024, meter.totalBytes())
    }

    @Test
    fun `分片完成不会从后续采样中扣掉已传输字节`() {
        val meter = TransferRateMeter(startedAtMs = 0L)
        repeat(16) { meter.addBytes(256L * 1024) }
        assertEquals(4L * 1024 * 1024 * 1000 / 5_000, meter.sample(5_000L))

        // 上一批分片已经离开在飞表，新一批继续传输；累计值不回退。
        repeat(32) { meter.addBytes(256L * 1024) }
        assertEquals(8L * 1024 * 1024 * 1000 / 5_000, meter.sample(10_000L))
        assertEquals(12L * 1024 * 1024, meter.totalBytes())
    }

    @Test
    fun `空闲周期为零且后续传输不受影响`() {
        val meter = TransferRateMeter(startedAtMs = 100L)
        assertEquals(0L, meter.sample(1_100L))

        meter.addBytes(300L * 1024)
        assertEquals(150L * 1024, meter.sample(3_100L))
        assertEquals(0L, meter.sample(5_100L))
    }
}
