package io.nekohasekai.sagernet.desktop

import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.Base64

class DesktopProfileStoreTest {

    @Test
    fun parsesAllSupportedProtocolsBase64SubscriptionAndBuildsExitVpsChain() {
        val ssPlain = "ss://2022-blake3-aes-128-gcm:SecretKey123@203.0.113.10:8443#My-Exit-VPS"
        val ssB64Creds = Base64.getEncoder().encodeToString("aes-128-gcm:pass".toByteArray(StandardCharsets.UTF_8))
        val ssSip002 = "ss://$ssB64Creds@198.51.100.2:443#SIP002"
        val vlessReality = "vless://11111111-1111-1111-1111-111111111111@192.0.2.50:443?security=reality&sni=example.com&fp=chrome&pbk=PUBKEY&sid=abcd#RealityNode"
        val trojan = "trojan://mypass@192.0.2.60:443?sni=trojan.example.com#TrojanNode"
        val hy2 = "hy2://hy2pass@192.0.2.70:443?sni=hy2.example.com#Hy2Node"
        val tuic = "tuic://22222222-2222-2222-2222-222222222222:tuicpass@192.0.2.80:443?congestion_control=bbr#TuicNode"
        val ssh = "ssh://root:sshpass@192.0.2.90:22#SshNode"

        val b64Sub = Base64.getEncoder().encodeToString(
            "$ssPlain\n$ssSip002\n$vlessReality\n$trojan\n$hy2\n$tuic\n$ssh".toByteArray(StandardCharsets.UTF_8),
        )
        val parsed = DesktopProfileStore.parseSubscriptionBody(b64Sub, group = "TestSub")
        assertEquals(7, parsed.size)
        assertEquals("TestSub", parsed[0].group)
        assertEquals("hysteria2", parsed[4].type)
        assertEquals("tuic", parsed[5].type)
        assertEquals("ssh", parsed[6].type)

        val dir = Files.createTempDirectory("tunxbox-desktop-store").toFile()
        try {
            val store = DesktopProfileStore(dir.resolve("state.json"))
            val state = DesktopState(
                selectedProfileId = parsed[2].id,
                exitVpsEnabled = true,
                exitVpsProfileId = parsed[0].id,
                ruProtection = true,
                byeDpiEnabled = true,
                networkMode = WindowsNetworkMode.WINTUN,
                profiles = parsed,
            )
            store.save(state)
            val reloaded = store.load()
            assertEquals(7, reloaded.profiles.size)

            val cfg = WindowsRuPolicy.buildFromDesktopState(reloaded, parsed[2], parsed[0], detectedDirectDns = "192.168.1.1")
            val root = JsonParser.parseString(cfg).asJsonObject
            val outbounds = root.getAsJsonArray("outbounds").map { it.asJsonObject }

            val proxyExit = outbounds.first { it.get("tag").asString == "proxy" }
            assertEquals("shadowsocks", proxyExit.get("type").asString)
            assertEquals(8443, proxyExit.get("server_port").asInt)
            assertEquals("entry-hop", proxyExit.get("detour").asString)

            val entryHop = outbounds.first { it.get("tag").asString == "entry-hop" }
            assertEquals("vless", entryHop.get("type").asString)
            assertEquals("byedpi", entryHop.get("detour").asString)
            assertTrue(entryHop.getAsJsonObject("tls").getAsJsonObject("reality").get("enabled").asBoolean)

            assertTrue(outbounds.any { it.get("tag").asString == "byedpi" && it.get("type").asString == "socks" })
        } finally {
            dir.deleteRecursively()
        }
    }
}
