package io.nekohasekai.sagernet.ui.diagnostics

import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.fmt.hysteria.hopPortsToSingboxList
import io.nekohasekai.sagernet.fmt.v2ray.StandardV2RayBean
import io.nekohasekai.sagernet.fmt.v2ray.parseV2Ray
import io.nekohasekai.sagernet.group.RawUpdater
import io.nekohasekai.sagernet.ktx.Logs
import io.nekohasekai.sagernet.ui.StartupApplicationShadow
import kotlinx.coroutines.runBlocking
import moe.matsuri.nb4a.utils.Util
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import java.io.ByteArrayOutputStream
import java.util.zip.Deflater

@Implements(value = Logs::class, isInAndroidSdk = false)
class LogsTestShadow {
    companion object {
        @JvmStatic @Implementation fun d(message: String) {}
        @JvmStatic @Implementation fun d(message: String, exception: Throwable) {}
        @JvmStatic @Implementation fun i(message: String) {}
        @JvmStatic @Implementation fun i(message: String, exception: Throwable) {}
        @JvmStatic @Implementation fun w(message: String) {}
        @JvmStatic @Implementation fun w(message: String, exception: Throwable) {}
        @JvmStatic @Implementation fun w(exception: Throwable) {}
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(application = SagerNet::class, shadows = [StartupApplicationShadow::class, LogsTestShadow::class], sdk = [28])
class DiagnosticMcpAndFixesTest {

    private class FakeBackend(var remoteControl: Boolean = true) : DiagnosticMcpProtocol.Backend {
        val actions = mutableListOf<String>()
        override fun isRemoteControlAllowed() = remoteControl
        override fun appStatus() = JSONObject().put("app", "TunXBox").put("vpnState", "Connected")
        override fun connectionDiagnostics() = JSONObject().put("profileId", 7L)
        override fun timeline() = JSONArray().put(JSONObject().put("stage", "VPN_START"))
        override fun activeConnections() = JSONObject().put("running", true).put("count", 2)
        override fun recentLogs(maxLines: Int) = JSONArray().put(JSONObject().put("message", "line1"))
        override fun profilesAndGroups() = JSONObject().put("selectedProfileId", 7L)
        override fun subscriptionDiagnostics() = JSONArray()
        override fun runUrlTest(profileId: Long?) = JSONObject().put("elapsedMs", 142)
        override fun runExtendedDiagnostics(profileId: Long?) = JSONObject().put("at", 1234L)
        override fun selectProfile(profileId: Long, reload: Boolean): JSONObject {
            actions += "select:$profileId:$reload"
            return JSONObject().put("selectedProfileId", profileId)
        }
        override fun controlVpn(action: String): JSONObject {
            actions += "vpn:$action"
            return JSONObject().put("action", action).put("accepted", true)
        }
        override fun updateSubscription(groupId: Long): JSONObject {
            actions += "sub:$groupId"
            return JSONObject().put("groupId", groupId).put("updated", true)
        }
    }

    @Test
    fun logRedactorMasksSecretsAndIdentifiers() {
        val raw = """
            {"uuid":"123e4567-e89b-12d3-a456-426614174000","password":"s3cr3t","private_key":"privABC","short_id":"abcd1234"}
            https://user99:pass88@example.com/sub?token=myTokenVal&pbk=pubKeyVal
        """.trimIndent()
        val redacted = DiagnosticLogRedactor.redact(raw)
        assertFalse(redacted.contains("123e4567-e89b-12d3-a456-426614174000"))
        assertFalse(redacted.contains("s3cr3t"))
        assertFalse(redacted.contains("privABC"))
        assertFalse(redacted.contains("abcd1234"))
        assertFalse(redacted.contains("user99:pass88"))
        assertFalse(redacted.contains("myTokenVal"))
        assertFalse(redacted.contains("pubKeyVal"))
        assertTrue(redacted.contains("[REDACTED]"))
    }

    @Test
    fun mcpProtocolEnforcesLanAuthHostAndOrigin() {
        val backend = FakeBackend()
        val headers = mapOf("host" to "192.168.1.10:8766", "authorization" to "Bearer secret123")

        val publicIpResp = DiagnosticMcpProtocol.handle(
            "GET", "/api/v1/status", emptyMap(), headers, "8.8.8.8", 8766, "secret123", null, backend
        ) { "<html/>" }
        assertEquals(403, publicIpResp.status)

        val noAuthResp = DiagnosticMcpProtocol.handle(
            "GET", "/api/v1/status", emptyMap(), mapOf("host" to "192.168.1.10:8766"), "192.168.1.50", 8766, "secret123", null, backend
        ) { "<html/>" }
        assertEquals(401, noAuthResp.status)

        val corsResp = DiagnosticMcpProtocol.handle(
            "GET", "/api/v1/status", emptyMap(),
            headers + ("origin" to "http://evil.example"),
            "192.168.1.50", 8766, "secret123", null, backend
        ) { "<html/>" }
        assertEquals(403, corsResp.status)

        val okResp = DiagnosticMcpProtocol.handle(
            "GET", "/api/v1/status", emptyMap(), headers, "192.168.1.50", 8766, "secret123", null, backend
        ) { "<html/>" }
        assertEquals(200, okResp.status)
        assertEquals("TunXBox", JSONObject(okResp.body).getString("app"))
    }

    @Test
    fun mcpJsonRpcInitializeToolsAndControlGating() {
        val backend = FakeBackend(remoteControl = false)
        val headers = mapOf("host" to "127.0.0.1:8766", "authorization" to "Bearer tok")

        val initResp = DiagnosticMcpProtocol.handle(
            "POST", "/mcp", emptyMap(), headers, "127.0.0.1", 8766, "tok",
            """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{}}""", backend
        ) { "" }
        assertEquals(200, initResp.status)
        val initJson = JSONObject(initResp.body)
        assertEquals(DiagnosticMcpProtocol.MCP_PROTOCOL_VERSION, initJson.getJSONObject("result").getString("protocolVersion"))

        val readOnlyToolsResp = DiagnosticMcpProtocol.handle(
            "POST", "/mcp", emptyMap(), headers, "127.0.0.1", 8766, "tok",
            """{"jsonrpc":"2.0","id":2,"method":"tools/list","params":{}}""", backend
        ) { "" }
        val readOnlyTools = JSONObject(readOnlyToolsResp.body).getJSONObject("result").getJSONArray("tools")
        assertEquals(8, readOnlyTools.length())

        // Control tool returns MCP tool error when allowRemoteControl == false
        val deniedCall = DiagnosticMcpProtocol.handle(
            "POST", "/mcp", emptyMap(), headers, "127.0.0.1", 8766, "tok",
            """{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"control_vpn","arguments":{"action":"reload"}}}""", backend
        ) { "" }
        assertTrue(JSONObject(deniedCall.body).getJSONObject("result").getBoolean("isError"))
        assertTrue(backend.actions.isEmpty())

        // All 11 tools exposed and control allowed when enabled
        backend.remoteControl = true
        val fullToolsResp = DiagnosticMcpProtocol.handle(
            "POST", "/mcp", emptyMap(), headers, "127.0.0.1", 8766, "tok",
            """{"jsonrpc":"2.0","id":4,"method":"tools/list","params":{}}""", backend
        ) { "" }
        val fullTools = JSONObject(fullToolsResp.body).getJSONObject("result").getJSONArray("tools")
        assertEquals(11, fullTools.length())

        val okCall = DiagnosticMcpProtocol.handle(
            "POST", "/mcp", emptyMap(), headers, "127.0.0.1", 8766, "tok",
            """{"jsonrpc":"2.0","id":5,"method":"tools/call","params":{"name":"control_vpn","arguments":{"action":"reload"}}}""", backend
        ) { "" }
        assertEquals(listOf("vpn:reload"), backend.actions)
        assertFalse(JSONObject(okCall.body).getJSONObject("result").getBoolean("isError"))
    }

    @Test
    fun yamlSafeConstructorAndUnknownNetworkPreservation() = runBlocking {
        // Arbitrary Java gadget class in YAML must be rejected cleanly by SafeConstructor
        val gadgetYaml = """
            proxies:
              - !!javax.script.ScriptEngineManager [!!java.net.URLClassLoader [[!!java.net.URL ["http://127.0.0.1/"]]]]
        """.trimIndent()
        val gadgetResult = RawUpdater.parseRaw(gadgetYaml)
        assertNull(gadgetResult)

        // Clash YAML with unknown network (e.g. xhttp) must preserve "xhttp" instead of coercing to "tcp"
        val xhttpYaml = """
            proxies:
              - name: test-xhttp
                type: vless
                server: example.com
                port: 443
                uuid: 123e4567-e89b-12d3-a456-426614174000
                network: xhttp
        """.trimIndent()
        val parsed = RawUpdater.parseRaw(xhttpYaml)
        assertNotNull(parsed)
        val bean = parsed!!.single() as StandardV2RayBean
        assertEquals("xhttp", bean.type)
    }

    @Test
    fun packetAddrAndHysteriaFixesHold() {
        val parsed = parseV2Ray(
            "vless://123e4567-e89b-12d3-a456-426614174000@example.com:443?type=ws&security=tls&packetEncoding=packetaddr&ed=notanumber#node"
        )
        assertEquals(1, parsed.packetEncoding)
        assertEquals(0, parsed.wsMaxEarlyData)

        assertEquals(listOf("443:443", "1000:2000", "8443:8443"), hopPortsToSingboxList("443,1000-2000,8443"))
    }

    @Test
    fun zlibDecompressRejectsBombsAboveLimit() {
        val raw = ByteArray(2048) { 'A'.code.toByte() }
        val baos = ByteArrayOutputStream()
        val deflater = Deflater()
        deflater.setInput(raw)
        deflater.finish()
        val buf = ByteArray(512)
        while (!deflater.finished()) {
            val n = deflater.deflate(buf)
            baos.write(buf, 0, n)
        }
        deflater.end()
        val compressed = baos.toByteArray()

        assertArrayEquals(raw, Util.zlibDecompress(compressed, maxBytes = 4096))
        try {
            Util.zlibDecompress(compressed, maxBytes = 1024)
            fail("Expected IllegalArgumentException for oversized compressed payload")
        } catch (_: IllegalArgumentException) {
            // Expected
        }
    }
}
