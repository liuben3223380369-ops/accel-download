package org.panboost.core.data

import java.net.InetAddress
import java.net.Socket
import javax.net.SocketFactory

/**
 * 下载专用 Socket 工厂（v7.6.0）：调大接收缓冲区 + 关 Nagle。
 *
 * ## 为什么值得单独做一个
 *
 * OkHttp 默认走 `SocketFactory.getDefault()`，内核接收缓冲区是系统
 * 默认值（Android 常见 64~256KB）。单连接吞吐上限受 BDP 约束：
 *
 * ```
 * 吞吐 <= rcvbuf / RTT
 * ```
 *
 * 4G/5G 下 RTT 30~80ms，256KB 缓冲区只能撑 ~3~8MB/s **每连接**。
 * 多连接并行时每连接都要吃一份，缓冲区偏小会明显压低总吞吐。
 * 调到 1MB 后同一 RTT 下单连接理论上限提到 12~33MB/s。
 *
 * 注意 Android 内核会用 `net.core.rmem_max` 静默截断（常见
 * 208KB~1MB），所以设 1MB 是"尽力而为"——设大了不会被拒，
 * 被截断也不会有副作用。
 *
 * `TCP_NODELAY`：分块下载是"写满一块就换下一块"的模式，Nagle
 * 会把小尾巴攒着等 ACK，块尾延迟直接体现为块切换变慢。
 *
 * ## 与 TLS 的关系
 *
 * OkHttp 的连接建立顺序是：
 * 1. `socketFactory.createSocket()` 拿到**未连接**的裸 socket
 * 2. `socket.connect(...)`
 * 3. 若为 https：`sslSocketFactory.createSocket(rawSocket, ...)`
 *    在裸 socket 上套 TLS
 *
 * 所以在这里设置的 socket 选项会**一路带到 TLS 连接**，不影响证书
 * 校验与 ALPN。
 */
class TunedSocketFactory(
    private val rcvBuf: Int = DEFAULT_RCV_BUF,
) : SocketFactory() {

    override fun createSocket(): Socket = tune(Socket())

    override fun createSocket(host: String, port: Int): Socket =
        tune(Socket()).also { it.connect(java.net.InetSocketAddress(host, port)) }

    override fun createSocket(
        host: String,
        port: Int,
        localHost: InetAddress,
        localPort: Int,
    ): Socket = tune(Socket()).also {
        it.bind(java.net.InetSocketAddress(localHost, localPort))
        it.connect(java.net.InetSocketAddress(host, port))
    }

    override fun createSocket(host: InetAddress, port: Int): Socket =
        tune(Socket()).also { it.connect(java.net.InetSocketAddress(host, port)) }

    override fun createSocket(
        address: InetAddress,
        port: Int,
        localAddress: InetAddress,
        localPort: Int,
    ): Socket = tune(Socket()).also {
        it.bind(java.net.InetSocketAddress(localAddress, localPort))
        it.connect(java.net.InetSocketAddress(address, port))
    }

    /**
     * 套用选项。
     *
     * 必须在 `connect()` **之前**设置 `receiveBufferSize`——内核在
     * 连接建立时确定窗口缩放因子，连上再改只影响后续 read 的
     * 预读行为，收益大打折扣。
     */
    private fun tune(s: Socket): Socket {
        runCatching { s.receiveBufferSize = rcvBuf }
        runCatching { s.tcpNoDelay = true }
        runCatching { s.keepAlive = true }
        return s
    }

    companion object {
        /**
         * 256KB 接收缓冲。
         *
         * 为什么不是 1MB：本引擎默认 512~1024 并发连接，每连接一份
         * 内核缓冲区。1MB × 1024 = 1GB 内核内存，在中低端机上足以
         * 触发 OOM killer。256KB（典型系统默认的 2~4 倍）已经能把
         * 低并发场景（单流兜底、8~32 线程）的 BDP 上限抬起来，而
         * 高并发时总吞吐本来就不受单连接缓冲区约束。
         */
        const val DEFAULT_RCV_BUF = 256 * 1024
    }
}
