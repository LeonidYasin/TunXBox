package io.nekohasekai.sagernet.ui.diagnostics

import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.Socket
import java.net.SocketAddress
import java.nio.channels.SocketChannel

/**
 * Eliminates NanoHTTPD 2.3.1's synchronous reverse-DNS PTR lookup (`InetAddress.getHostName()` in
 * `HTTPSession.<init>`), which blocks every incoming LAN request for ~10 seconds on Android when
 * PTR records for private LAN IPs are unresolved.
 */
object LanNanoHttpdSocket {
    fun withoutReverseDns(addr: InetAddress?): InetAddress? {
        if (addr == null || addr.isLoopbackAddress || addr.isAnyLocalAddress) return addr
        val hostIp = addr.hostAddress ?: return addr
        return runCatching { InetAddress.getByAddress(hostIp, addr.address) }.getOrDefault(addr)
    }

    fun wrapWithoutReverseDns(socket: Socket): Socket {
        runCatching { socket.tcpNoDelay = true }
        val fastAddr = withoutReverseDns(socket.inetAddress)
        return object : Socket() {
            override fun getInetAddress(): InetAddress? = fastAddr
            override fun getLocalAddress(): InetAddress = socket.localAddress
            override fun getPort(): Int = socket.port
            override fun getLocalPort(): Int = socket.localPort
            override fun getRemoteSocketAddress(): SocketAddress? = socket.remoteSocketAddress
            override fun getLocalSocketAddress(): SocketAddress? = socket.localSocketAddress
            override fun getChannel(): SocketChannel? = socket.channel
            override fun getInputStream(): InputStream = socket.getInputStream()
            override fun getOutputStream(): OutputStream = socket.getOutputStream()
            override fun setTcpNoDelay(on: Boolean) { socket.tcpNoDelay = on }
            override fun getTcpNoDelay(): Boolean = socket.tcpNoDelay
            override fun setSoLinger(on: Boolean, linger: Int) = socket.setSoLinger(on, linger)
            override fun getSoLinger(): Int = socket.soLinger
            override fun sendUrgentData(data: Int) = socket.sendUrgentData(data)
            override fun setOOBInline(on: Boolean) { socket.oobInline = on }
            override fun getOOBInline(): Boolean = socket.oobInline
            override fun setSoTimeout(timeout: Int) { socket.soTimeout = timeout }
            override fun getSoTimeout(): Int = socket.soTimeout
            override fun setSendBufferSize(size: Int) { socket.sendBufferSize = size }
            override fun getSendBufferSize(): Int = socket.sendBufferSize
            override fun setReceiveBufferSize(size: Int) { socket.receiveBufferSize = size }
            override fun getReceiveBufferSize(): Int = socket.receiveBufferSize
            override fun setKeepAlive(on: Boolean) { socket.keepAlive = on }
            override fun getKeepAlive(): Boolean = socket.keepAlive
            override fun setTrafficClass(tc: Int) { socket.trafficClass = tc }
            override fun getTrafficClass(): Int = socket.trafficClass
            override fun setReuseAddress(on: Boolean) { socket.reuseAddress = on }
            override fun getReuseAddress(): Boolean = socket.reuseAddress
            override fun close() = socket.close()
            override fun shutdownInput() = socket.shutdownInput()
            override fun shutdownOutput() = socket.shutdownOutput()
            override fun isConnected(): Boolean = socket.isConnected
            override fun isBound(): Boolean = socket.isBound
            override fun isClosed(): Boolean = socket.isClosed
            override fun isInputShutdown(): Boolean = socket.isInputShutdown
            override fun isOutputShutdown(): Boolean = socket.isOutputShutdown
            override fun toString(): String = socket.toString()
        }
    }
}
