package io.nekohasekai.sagernet.bg.proto

import android.os.SystemClock
import io.nekohasekai.sagernet.bg.GuardedProcessPool
import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.fmt.buildConfig
import io.nekohasekai.sagernet.ktx.Logs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import libcore.Libcore
import moe.matsuri.nb4a.net.LocalResolverImpl
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.URL

data class SpeedBenchmarkResult(
    val bytesPerSecond: Long,
    val bytesTransferred: Long,
    val elapsedMs: Long,
)

/**
 * Isolated single-profile throughput probe bypassing any active VPN tunnel via `protect_path`.
 * Injects one ephemeral loopback SOCKS5 inbound into `buildConfig(forTest = true)` so speed can
 * be measured without modifying `libcore.aar` or touching active VPN traffic.
 */
class SpeedTestInstance(
    profile: ProxyEntity,
    private val speedUrl: String = DEFAULT_SPEED_URL,
    private val maxBytes: Int = DEFAULT_MAX_BYTES,
    private val timeoutMs: Int = DEFAULT_TIMEOUT_MS,
    private val byeDpiOverridePresetId: String? = null,
) : BoxInstance(profile) {

    private var socksPort: Int = 0

    companion object {
        const val DEFAULT_SPEED_URL = "https://speed.cloudflare.com/__down?bytes=262144"
        const val DEFAULT_MAX_BYTES = 256 * 1024
        const val DEFAULT_TIMEOUT_MS = 2_500
        private const val MIN_MEANINGFUL_BYTES = 16 * 1024L

        internal suspend fun <T> runWithTimeoutOrNull(timeoutMs: Long, block: suspend () -> T?): T? {
            return try {
                withTimeout(timeoutMs) { block() }
            } catch (_: TimeoutCancellationException) {
                null
            } catch (cancelled: CancellationException) {
                throw cancelled
            }
        }
    }

    suspend fun measure(): SpeedBenchmarkResult? = withContext(Dispatchers.IO) {
        socksPort = reserveLoopbackPort()
        processes = GuardedProcessPool { Logs.w(it) }
        var conn: HttpURLConnection? = null
        try {
            runWithTimeoutOrNull(timeoutMs.toLong() + 1_500L) {
                init()
                launch()
                if (processes.processCount > 0) delay(350)
                val proxy = Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", socksPort))
                val target = URL(speedUrl)
                val opened = (target.openConnection(proxy) as HttpURLConnection).apply {
                    connectTimeout = timeoutMs
                    readTimeout = timeoutMs
                    instanceFollowRedirects = true
                    setRequestProperty("Accept-Encoding", "identity")
                    setRequestProperty("User-Agent", "TunXBox-SpeedCheck/1.0")
                }
                conn = opened
                val code = opened.responseCode
                if (code !in 200..299) return@runWithTimeoutOrNull null
                val buffer = ByteArray(16_384)
                var total = 0L
                val started = SystemClock.elapsedRealtime()
                opened.inputStream.use { input ->
                    while (total < maxBytes) {
                        if (SystemClock.elapsedRealtime() - started >= timeoutMs) break
                        val n = input.read(buffer)
                        if (n < 0) break
                        total += n
                    }
                }
                val elapsed = (SystemClock.elapsedRealtime() - started).coerceAtLeast(1L)
                if (total < MIN_MEANINGFUL_BYTES) return@runWithTimeoutOrNull null
                SpeedBenchmarkResult(
                    bytesPerSecond = (total * 1000L) / elapsed,
                    bytesTransferred = total,
                    elapsedMs = elapsed,
                )
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        } finally {
            runCatching { conn?.disconnect() }
            runCatching { close() }
        }
    }

    override fun buildConfig() {
        val base = buildConfig(profile, true, byeDpiOverridePresetId = byeDpiOverridePresetId)
        val root = JSONObject(base.config)
        val inbounds = root.optJSONArray("inbounds") ?: JSONArray()
        val socks = JSONObject()
            .put("type", "socks")
            .put("tag", "speed-in")
            .put("listen", "127.0.0.1")
            .put("listen_port", socksPort)
        val updated = JSONArray().put(socks)
        for (i in 0 until inbounds.length()) {
            updated.put(inbounds.get(i))
        }
        root.put("inbounds", updated)
        base.config = root.toString()
        config = base
    }

    override suspend fun loadConfig() {
        box = Libcore.newSingBoxInstance(config.config, LocalResolverImpl)
    }

    private fun reserveLoopbackPort(): Int =
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
}
