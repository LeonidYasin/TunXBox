package io.nekohasekai.sagernet.ui.diagnostics

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import io.nekohasekai.sagernet.BuildConfig
import io.nekohasekai.sagernet.ui.LanProxyAddress
import org.json.JSONArray
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean

/**
 * LocalSend-inspired dual-layer LAN & Android Hotspot discovery responder/beacon:
 * 1) Periodic UDP announcements + on-demand replies (`TUNXBOX_DISCOVER`) on port 8767
 *    sent to both link-local multicast (`224.0.0.167`, tolerated by Android stacks) and
 *    global/interface directed broadcast (`255.255.255.255` + `x.x.x.255`), bound outside VPN
 *    whenever a physical `WIFI`/`ETHERNET` network handle is present.
 * 2) Clients on restricted AP-isolation or Android Hotspot networks fall back to scanning
 *    `:8766/api/v1/health` across the `/24` subnet.
 *
 * Security invariant: announcements never contain the Bearer token.
 */
class LanDiscoveryService(
    private val context: Context,
    private val boundHttpPort: Int,
) {
    companion object {
        const val DISCOVERY_PORT = 8767
        const val MULTICAST_GROUP = "224.0.0.167"
        const val DISCOVER_PROBE_TOKEN = "TUNXBOX_DISCOVER"
        private const val ANNOUNCE_INTERVAL_MS = 4_000L

        private val VIRTUAL_IFACE_PREFIXES = listOf("tun", "tap", "ppp", "dummy", "lo", "rmnet", "ccmni", "v4-rmnet")

        fun isPhysicalLanInterface(name: String?): Boolean {
            val lower = name?.trim()?.lowercase().orEmpty()
            if (lower.isEmpty()) return false
            return VIRTUAL_IFACE_PREFIXES.none { lower.startsWith(it) }
        }

        fun physicalLanEntries(entries: List<LanProxyAddress.Entry>): List<LanProxyAddress.Entry> =
            entries.filter { isPhysicalLanInterface(it.interfaceName) }

        fun findPhysicalLanEntries(): List<LanProxyAddress.Entry> = physicalLanEntries(LanProxyAddress.find())

        fun collectBroadcastTargets(): List<String> {
            val targets = linkedSetOf("255.255.255.255", MULTICAST_GROUP)
            runCatching {
                for (ni in Collections.list(NetworkInterface.getNetworkInterfaces())) {
                    if (!ni.isUp || ni.isLoopback || !isPhysicalLanInterface(ni.name)) continue
                    for (ia in ni.interfaceAddresses) {
                        val b = ia.broadcast as? Inet4Address ?: continue
                        val addr = b.hostAddress?.trim().orEmpty()
                        if (addr.isNotEmpty() && addr != "0.0.0.0") {
                            targets += addr
                        }
                    }
                }
            }
            return targets.toList()
        }

        fun buildAnnouncementJson(
            httpPort: Int,
            entries: List<LanProxyAddress.Entry>,
            versionName: String = BuildConfig.VERSION_NAME,
            deviceModel: String = "${Build.MANUFACTURER} ${Build.MODEL}".trim(),
        ): JSONObject {
            val urls = JSONArray()
            val ips = JSONArray()
            entries.forEach { entry ->
                ips.put(entry.host)
                urls.put("http://${entry.host}:$httpPort")
            }
            return JSONObject()
                .put("service", "tunxbox-mcp")
                .put("app", "TunXBox")
                .put("version", versionName)
                .put("device", deviceModel)
                .put("port", httpPort)
                .put("discoveryPort", DISCOVERY_PORT)
                .put("ips", ips)
                .put("urls", urls)
                .put("healthPath", "/api/v1/health")
        }
    }

    private val running = AtomicBoolean(true)
    private var listenerSocket: DatagramSocket? = null
    private var senderThread: Thread? = null
    private var receiverThread: Thread? = null

    fun start() {
        val multicastAddr = runCatching { InetAddress.getByName(MULTICAST_GROUP) }.getOrNull()
        val groupSock: DatagramSocket? = runCatching {
            MulticastSocket(null).apply {
                reuseAddress = true
                broadcast = true
                timeToLive = 2
                bind(InetSocketAddress(DISCOVERY_PORT))
                if (multicastAddr != null) {
                    runCatching { joinGroup(multicastAddr) }
                    runCatching {
                        for (ni in Collections.list(NetworkInterface.getNetworkInterfaces())) {
                            if (ni.isUp && !ni.isLoopback && isPhysicalLanInterface(ni.name)) {
                                runCatching { joinGroup(InetSocketAddress(multicastAddr, DISCOVERY_PORT), ni) }
                            }
                        }
                    }
                }
            }
        }.getOrElse {
            runCatching {
                DatagramSocket(null).apply {
                    reuseAddress = true
                    broadcast = true
                    bind(InetSocketAddress(DISCOVERY_PORT))
                }
            }.getOrNull()
        }

        if (groupSock != null) {
            listenerSocket = groupSock
            receiverThread = Thread {
                val buf = ByteArray(1024)
                while (running.get()) {
                    try {
                        val packet = DatagramPacket(buf, buf.size)
                        groupSock.receive(packet)
                        val msg = String(packet.data, packet.offset, packet.length, Charsets.UTF_8).trim()
                        if (msg.contains(DISCOVER_PROBE_TOKEN)) {
                            val payload = buildAnnouncementBytes()
                            val reply = DatagramPacket(payload, payload.size, packet.address, packet.port)
                            runCatching { groupSock.send(reply) }
                        }
                    } catch (_: Throwable) {
                        if (!running.get()) break
                    }
                }
            }.apply {
                name = "tunxbox-udp-discovery-rx"
                isDaemon = true
                start()
            }
        }

        senderThread = Thread {
            while (running.get()) {
                runCatching { sendBeaconBurst() }
                try {
                    Thread.sleep(ANNOUNCE_INTERVAL_MS)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }.apply {
            name = "tunxbox-udp-discovery-tx"
            isDaemon = true
            start()
        }
    }

    fun stop() {
        running.set(false)
        runCatching { listenerSocket?.close() }
        listenerSocket = null
        runCatching { senderThread?.interrupt() }
        runCatching { receiverThread?.interrupt() }
        senderThread = null
        receiverThread = null
    }

    private fun buildAnnouncementBytes(): ByteArray =
        buildAnnouncementJson(boundHttpPort, findPhysicalLanEntries())
            .toString()
            .toByteArray(Charsets.UTF_8)

    private fun sendBeaconBurst() {
        val payload = buildAnnouncementBytes()
        val targets = collectBroadcastTargets()
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val physicalNetwork = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && cm != null) {
            cm.allNetworks.firstOrNull { net ->
                val caps = cm.getNetworkCapabilities(net) ?: return@firstOrNull false
                !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                    (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                        caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))
            }
        } else {
            null
        }

        val sock = DatagramSocket().apply {
            broadcast = true
            if (physicalNetwork != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                runCatching { physicalNetwork.bindSocket(this) }
            }
        }
        try {
            for (host in targets) {
                val addr = runCatching { InetAddress.getByName(host) }.getOrNull() ?: continue
                runCatching {
                    sock.send(DatagramPacket(payload, payload.size, addr, DISCOVERY_PORT))
                }
            }
        } finally {
            runCatching { sock.close() }
        }
    }
}
