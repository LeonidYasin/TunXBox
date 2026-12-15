package io.nekohasekai.sagernet.desktop

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URI
import java.nio.charset.StandardCharsets

data class DesktopLeakAuditResult(
    val tunnelExitIp: String?,
    val directRuOk: Boolean,
    val directRuDetails: String,
    val error: String? = null,
)

/**
 * Runs on-demand tunnel exit IP and RU direct-route self-checks, plus aggregates process (.exe) telemetry
 * from tunxbox-core daemon runtime snapshots.
 */
object DesktopLeakAuditor {

    fun runAudit(mixedPort: Int, checkExternalProxy: Boolean): DesktopLeakAuditResult {
        val exitIp = if (checkExternalProxy) {
            runCatching {
                val proxy = Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", mixedPort))
                val conn = (URI("https://api.ipify.org?format=json").toURL().openConnection(proxy) as HttpURLConnection).apply {
                    connectTimeout = 8000
                    readTimeout = 8000
                    setRequestProperty("User-Agent", "TunXBox-Audit/1.7.1")
                }
                val body = conn.inputStream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
                JsonParser.parseString(body).asJsonObject.get("ip")?.asString
            }.getOrNull()
        } else {
            null
        }

        val (ruOk, ruMsg) = runCatching {
            val t0 = System.currentTimeMillis()
            val conn = (URI("https://yandex.ru/").toURL().openConnection(Proxy.NO_PROXY) as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = 6000
                readTimeout = 6000
                setRequestProperty("User-Agent", "TunXBox-Audit/1.7.1")
            }
            val code = conn.responseCode
            val ms = System.currentTimeMillis() - t0
            (code in 200..399) to "HTTP $code (${ms} ms direct)"
        }.getOrElse { false to (it.message ?: "Direct RU probe failed") }

        return DesktopLeakAuditResult(
            tunnelExitIp = exitIp,
            directRuOk = ruOk,
            directRuDetails = ruMsg,
        )
    }

    fun buildTelemetrySummary(snapshot: JsonObject?): JsonObject {
        if (snapshot == null) {
            return JsonObject().apply {
                addProperty("available", false)
                add("processes", JsonArray())
            }
        }
        data class Stats(var count: Int = 0, var direct: Int = 0, var proxy: Int = 0, var blocked: Int = 0, val hosts: MutableSet<String> = LinkedHashSet())
        val byProc = LinkedHashMap<String, Stats>()

        fun consume(arr: JsonArray?) {
            if (arr == null) return
            for (el in arr) {
                val obj = el.takeIf { it.isJsonObject }?.asJsonObject ?: continue
                val procRaw = obj.get("process")?.asString?.ifBlank { "unknown" } ?: "unknown"
                val proc = procRaw.substringAfterLast('\\').substringAfterLast('/')
                val outbound = obj.get("outbound")?.asString.orEmpty()
                val rule = obj.get("rule")?.asString.orEmpty()
                val host = obj.get("destHost")?.asString.orEmpty()
                val st = byProc.getOrPut(proc) { Stats() }
                st.count++
                when {
                    outbound.contains("reject", ignoreCase = true) || rule.contains("reject", ignoreCase = true) -> st.blocked++
                    outbound == "direct" -> st.direct++
                    else -> st.proxy++
                }
                if (host.isNotBlank() && st.hosts.size < 5) st.hosts += host
            }
        }

        consume(snapshot.getAsJsonArray("active"))
        consume(snapshot.getAsJsonArray("recentClosed"))

        val list = JsonArray()
        for ((proc, st) in byProc.entries.sortedByDescending { it.value.count }) {
            list.add(JsonObject().apply {
                addProperty("process", proc)
                addProperty("total", st.count)
                addProperty("proxy", st.proxy)
                addProperty("direct", st.direct)
                addProperty("blocked", st.blocked)
                addProperty("sampleHosts", st.hosts.joinToString(", "))
            })
        }
        return JsonObject().apply {
            addProperty("available", true)
            addProperty("activeCount", snapshot.get("activeCount")?.asInt ?: 0)
            add("processes", list)
        }
    }
}
