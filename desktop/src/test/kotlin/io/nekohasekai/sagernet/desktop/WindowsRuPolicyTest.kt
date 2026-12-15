package io.nekohasekai.sagernet.desktop

import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WindowsRuPolicyTest {

    @Test
    fun wintunRuProtectionGeneratesProcessExclusionsIpv4OnlyAndStunBlock() {
        val json = WindowsRuPolicy.buildConfigJson(
            WindowsProfileOptions(
                networkMode = WindowsNetworkMode.WINTUN,
                ruProtection = true,
                excludedProcesses = listOf("sberbank.exe", "C:\\Program Files\\Bank\\Client.exe"),
            ),
        )
        val root = JsonParser.parseString(json).asJsonObject
        val dns = root.getAsJsonObject("dns")
        assertEquals("ipv4_only", dns.get("strategy").asString)

        val inbounds = root.getAsJsonArray("inbounds").map { it.asJsonObject }
        assertTrue(inbounds.any { it.get("type").asString == "tun" && it.get("interface_name").asString == "TunXBox" })
        assertTrue(inbounds.any { it.get("type").asString == "mixed" })

        val route = root.getAsJsonObject("route")
        assertTrue(route.get("auto_detect_interface").asBoolean)
        assertTrue(route.get("find_process").asBoolean)

        val rules = route.getAsJsonArray("rules").map { it.asJsonObject }
        assertTrue(rules.any { it.has("ip_version") && it.get("ip_version").asInt == 6 && it.get("action").asString == "reject" })
        assertTrue(rules.any { it.get("network")?.asString == "udp" && it.get("action")?.asString == "reject" })
        assertTrue(rules.any { it.has("process_name") && it.get("outbound").asString == "direct" })
        assertTrue(rules.any { it.has("process_path") && it.get("outbound").asString == "direct" })
        assertTrue(rules.any { it.has("domain_suffix") && it.get("outbound").asString == "direct" })
    }

    @Test
    fun systemProxyAndExitVpsChainCorrectlyWithoutTunInbound() {
        val json = WindowsRuPolicy.buildConfigJson(
            WindowsProfileOptions(
                networkMode = WindowsNetworkMode.SYSTEM_PROXY,
                ruProtection = false,
                primaryOutbound = WindowsOutboundSpec(tag = "proxy", type = "socks", server = "10.0.0.2", serverPort = 1080),
                exitVpsOutbound = WindowsOutboundSpec(tag = "exit-vps", type = "shadowsocks", server = "203.0.113.10", serverPort = 8443),
            ),
        )
        val root = JsonParser.parseString(json).asJsonObject
        val inbounds = root.getAsJsonArray("inbounds").map { it.asJsonObject }
        assertFalse(inbounds.any { it.get("type").asString == "tun" })
        assertTrue(inbounds.any { it.get("type").asString == "mixed" })

        val outbounds = root.getAsJsonArray("outbounds").map { it.asJsonObject }
        val primary = outbounds.first { it.get("tag").asString == "proxy" }
        assertEquals("exit-vps", primary.get("detour").asString)
        assertTrue(outbounds.any { it.get("tag").asString == "exit-vps" && it.get("type").asString == "shadowsocks" })
    }
}
