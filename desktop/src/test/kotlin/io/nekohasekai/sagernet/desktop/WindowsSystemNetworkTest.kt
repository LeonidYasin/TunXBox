package io.nekohasekai.sagernet.desktop

import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WindowsSystemNetworkTest {

    @Test
    fun parsesPhysicalIpv4DnsSkippingTunAndLoopback() {
        val raw = """
            172.19.0.2
            127.0.0.1
            192.168.1.1
            0.0.0.0
            77.88.8.8
            fe80::1
            192.168.1.1
        """.trimIndent()
        assertEquals(listOf("192.168.1.1", "77.88.8.8"), WindowsSystemNetwork.parseDnsServers(raw))
    }

    @Test
    fun aggregatesTelemetryByExecutableProcess() {
        val sampleSnap = """
            {
              "running": true,
              "activeCount": 2,
              "active": [
                {"process": "C:\\Program Files\\Google\\Chrome\\Application\\chrome.exe", "outbound": "proxy", "rule": "final", "destHost": "youtube.com"},
                {"process": "C:\\Apps\\Sber\\sberbank.exe", "outbound": "direct", "rule": "process_name=[sberbank.exe]", "destHost": "sberbank.ru"}
              ],
              "recentClosed": [
                {"process": "chrome.exe", "outbound": "reject", "rule": "ip_version=6", "destHost": "stun.l.google.com"}
              ]
            }
        """.trimIndent()
        val summary = DesktopLeakAuditor.buildTelemetrySummary(JsonParser.parseString(sampleSnap).asJsonObject)
        assertTrue(summary.get("available").asBoolean)
        val procs = summary.getAsJsonArray("processes").map { it.asJsonObject }
        assertEquals(2, procs.size)
        val chrome = procs.first { it.get("process").asString == "chrome.exe" }
        assertEquals(2, chrome.get("total").asInt)
        assertEquals(1, chrome.get("proxy").asInt)
        assertEquals(1, chrome.get("blocked").asInt)
    }
}
