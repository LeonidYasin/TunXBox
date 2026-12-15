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
    fun parsesVlessRealityShadowsocksTrojanAndBuildsExitVpsChain() {
        val ssPlain = "ss://2022-blake3-aes-128-gcm:SecretKey123@203.0.113.10:8443#My-Exit-VPS"
        val ssB64Creds = Base64.getEncoder().encodeToString("aes-128-gcm:pass".toByteArray(StandardCharsets.UTF_8))
        val ssSip002 = "ss://$ssB64Creds@198.51.100.2:443#SIP002"
        val vlessReality = "vless://11111111-1111-1111-1111-111111111111@192.0.2.50:443?security=reality&sni=example.com&fp=chrome&pbk=PUBKEY&sid=abcd#RealityNode"
        val trojan = "trojan://mypass@192.0.2.60:443?sni=trojan.example.com#TrojanNode"

        val parsed = DesktopProfileStore.parseLinkOrJson("$ssPlain\n$ssSip002\n$vlessReality\n$trojan")
        assertEquals(4, parsed.size)
        assertEquals("My-Exit-VPS", parsed[0].name)
        assertEquals("shadowsocks", parsed[0].type)
        assertEquals("SIP002", parsed[1].name)
        assertEquals("vless", parsed[2].type)
        assertEquals("trojan", parsed[3].type)

        val dir = Files.createTempDirectory("tunxbox-desktop-store").toFile()
        try {
            val store = DesktopProfileStore(dir.resolve("state.json"))
            val state = DesktopState(
                selectedProfileId = parsed[2].id,
                exitVpsEnabled = true,
                exitVpsProfileId = parsed[0].id,
                ruProtection = true,
                networkMode = WindowsNetworkMode.SYSTEM_PROXY,
                profiles = parsed,
            )
            store.save(state)
            val reloaded = store.load()
            assertEquals(4, reloaded.profiles.size)

            val cfg = WindowsRuPolicy.buildFromDesktopState(reloaded, parsed[2], parsed[0])
            val root = JsonParser.parseString(cfg).asJsonObject
            val outbounds = root.getAsJsonArray("outbounds").map { it.asJsonObject }
            val proxy = outbounds.first { it.get("tag").asString == "proxy" }
            assertEquals("vless", proxy.get("type").asString)
            assertEquals("exit-vps", proxy.get("detour").asString)
            assertTrue(proxy.getAsJsonObject("tls").getAsJsonObject("reality").get("enabled").asBoolean)

            val exitVps = outbounds.first { it.get("tag").asString == "exit-vps" }
            assertEquals("shadowsocks", exitVps.get("type").asString)
            assertEquals(8443, exitVps.get("server_port").asInt)
        } finally {
            dir.deleteRecursively()
        }
    }
}
