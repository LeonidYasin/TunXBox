package io.nekohasekai.sagernet.ui.diagnostics

import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.fmt.hysteria.hopPortsToSingboxList
import io.nekohasekai.sagernet.fmt.v2ray.StandardV2RayBean
import io.nekohasekai.sagernet.fmt.v2ray.parseV2Ray
import io.nekohasekai.sagernet.fmt.v2ray.toUriVMessVLESSTrojan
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
        override fun recentLogs(maxLines: Int, source: String) = JSONArray().put(JSONObject().put("source", source).put("message", "line1"))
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
        override fun getUiState() = JSONObject().put("uiMode", "tv").put("foregroundAvailable", true)
        override fun captureUiScreenshot() = JSONObject()
            .put("width", 1280)
            .put("height", 720)
            .put("mimeType", "image/png")
            .put("_mcp_image_base64", "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNk+M9QDwADhgGAWjR9awAAAABJRU5ErkJggg==")
        override fun getByeDpiStatus() = JSONObject().put("defaultStandalonePresetId", "tls_split")
        override fun getProfileDetails(profileId: Long) = JSONObject().put("id", profileId).put("configCompatible", true)
        override fun performUiAction(action: String, arg: String?, index: Int): JSONObject {
            actions += "ui:$action:${arg.orEmpty()}:$index"
            return JSONObject().put("action", action).put("accepted", true)
        }
        override fun createByeDpiStandalone(groupId: Long?, presetId: String?, select: Boolean, connect: Boolean): JSONObject {
            actions += "byedpi_standalone:$groupId:$presetId:$select:$connect"
            return JSONObject().put("profileId", 99L)
        }
        override fun configureProfileByeDpi(profileId: Long, mode: String, reload: Boolean): JSONObject {
            actions += "byedpi_cfg:$profileId:$mode:$reload"
            return JSONObject().put("profileId", profileId).put("mode", mode)
        }
        override fun tuneByeDpiProfile(profileId: Long?, groupId: Long?, quickMode: Boolean): JSONObject {
            actions += "byedpi_tune:$profileId:$groupId:$quickMode"
            return JSONObject().put("chosenModeOrPresetId", "tls_split")
        }
        override fun runGroupQualityCheck(groupId: Long?, profileId: Long?, measureSpeed: Boolean): JSONObject {
            actions += "quality:$groupId:$profileId:$measureSpeed"
            return JSONObject().put("started", true)
        }
        override fun configureAutoFailover(
            enabled: Boolean?,
            profileIds: List<Long>?,
            useRecommendedOrder: Boolean,
            smartRanking: Boolean?,
            rerankNow: Boolean,
        ): JSONObject {
            actions += "failover:$enabled:$useRecommendedOrder:$smartRanking:$rerankNow"
            return JSONObject().put("autoFailoverEnabled", enabled ?: false)
        }
        override fun configureTvOverlay(mode: String?, testBanner: Boolean, durationSeconds: Int?): JSONObject {
            actions += "overlay:$mode:$testBanner:$durationSeconds"
            return JSONObject().put("mode", mode ?: "off").put("durationSeconds", durationSeconds ?: 5)
        }
        override fun updateRuntimeSettings(settings: JSONObject): JSONObject {
            actions += "settings:${settings.optInt("log_level", -1)}"
            return JSONObject().put("logLevel", settings.optInt("log_level", 0))
        }
        override fun manageProfile(action: String, args: JSONObject): JSONObject {
            actions += "manage:$action"
            return JSONObject().put("action", action)
        }
        override fun uploadApkUpdate(args: JSONObject): JSONObject {
            actions += "apk:${args.optString("action")}"
            return JSONObject().put("verified", true).put("action", args.optString("action"))
        }
        override fun runDiagnosticSandbox(args: JSONObject): JSONObject {
            val action = DiagnosticSandboxPolicy.normalizeAction(args.optString("action"))
            actions += "sandbox:$action"
            return JSONObject().put("action", action).put("ok", true)
        }
        override fun runCli(args: JSONObject): JSONObject {
            actions += "cli:${args.optString("command").ifBlank { args.optString("script") }}"
            return JSONObject().put("ok", true).put("exitCode", 0).put("output", "cli-ok")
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
        assertEquals(13, readOnlyTools.length())

        val screenshotResp = DiagnosticMcpProtocol.handle(
            "POST", "/mcp", emptyMap(), headers, "127.0.0.1", 8766, "tok",
            """{"jsonrpc":"2.0","id":21,"method":"tools/call","params":{"name":"capture_ui_screenshot","arguments":{}}}""", backend
        ) { "" }
        val screenshotContent = JSONObject(screenshotResp.body).getJSONObject("result").getJSONArray("content")
        assertEquals(2, screenshotContent.length())
        assertEquals("image", screenshotContent.getJSONObject(0).getString("type"))
        assertEquals("image/png", screenshotContent.getJSONObject(0).getString("mimeType"))
        assertEquals("text", screenshotContent.getJSONObject(1).getString("type"))
        assertFalse(screenshotContent.getJSONObject(1).getString("text").contains("_mcp_image_base64"))

        // Control tool returns MCP tool error when allowRemoteControl == false
        val deniedCall = DiagnosticMcpProtocol.handle(
            "POST", "/mcp", emptyMap(), headers, "127.0.0.1", 8766, "tok",
            """{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"control_vpn","arguments":{"action":"reload"}}}""", backend
        ) { "" }
        assertTrue(JSONObject(deniedCall.body).getJSONObject("result").getBoolean("isError"))
        assertTrue(backend.actions.isEmpty())

        // All 30 tools exposed and control allowed when enabled
        backend.remoteControl = true
        val fullToolsResp = DiagnosticMcpProtocol.handle(
            "POST", "/mcp", emptyMap(), headers, "127.0.0.1", 8766, "tok",
            """{"jsonrpc":"2.0","id":4,"method":"tools/list","params":{}}""", backend
        ) { "" }
        val fullTools = JSONObject(fullToolsResp.body).getJSONObject("result").getJSONArray("tools")
        assertEquals(30, fullTools.length())
        val toolNames = (0 until fullTools.length()).map { fullTools.getJSONObject(it).getString("name") }
        assertTrue(toolNames.contains("run_diagnostic_sandbox"))
        assertTrue(toolNames.contains("run_cli"))
        assertTrue(toolNames.contains("get_app_telemetry"))
        assertTrue(toolNames.contains("configure_ru_protection"))
        assertTrue(toolNames.contains("configure_direct_domains"))

        val okCall = DiagnosticMcpProtocol.handle(
            "POST", "/mcp", emptyMap(), headers, "127.0.0.1", 8766, "tok",
            """{"jsonrpc":"2.0","id":5,"method":"tools/call","params":{"name":"control_vpn","arguments":{"action":"reload"}}}""", backend
        ) { "" }
        assertEquals(listOf("vpn:reload"), backend.actions)
        assertFalse(JSONObject(okCall.body).getJSONObject("result").getBoolean("isError"))

        val byedpiCall = DiagnosticMcpProtocol.handle(
            "POST", "/mcp", emptyMap(), headers, "127.0.0.1", 8766, "tok",
            """{"jsonrpc":"2.0","id":6,"method":"tools/call","params":{"name":"create_byedpi_standalone","arguments":{"preset_id":"tls_split","connect":true}}}""", backend
        ) { "" }
        assertFalse(JSONObject(byedpiCall.body).getJSONObject("result").getBoolean("isError"))
        assertTrue(backend.actions.last().startsWith("byedpi_standalone:"))

        val apkCall = DiagnosticMcpProtocol.handle(
            "POST", "/mcp", emptyMap(), headers, "127.0.0.1", 8766, "tok",
            """{"jsonrpc":"2.0","id":7,"method":"tools/call","params":{"name":"upload_apk_update","arguments":{"action":"status"}}}""", backend
        ) { "" }
        assertFalse(JSONObject(apkCall.body).getJSONObject("result").getBoolean("isError"))
        assertEquals("apk:status", backend.actions.last())

        val overlayCall = DiagnosticMcpProtocol.handle(
            "POST", "/mcp", emptyMap(), headers, "127.0.0.1", 8766, "tok",
            """{"jsonrpc":"2.0","id":8,"method":"tools/call","params":{"name":"configure_tv_overlay","arguments":{"mode":"alerts_only","duration_seconds":7}}}""", backend
        ) { "" }
        assertFalse(JSONObject(overlayCall.body).getJSONObject("result").getBoolean("isError"))
        assertEquals("overlay:alerts_only:false:7", backend.actions.last())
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
        assertNull(parsed.wsMaxEarlyData)

        val xhttpParsed = parseV2Ray(
            "vless://123e4567-e89b-12d3-a456-426614174000@cdn.example.com:443?type=xhttp&host=cdn.example.com&path=/xhttp&mode=stream-up&security=reality&pbk=pubKey#xhttpNode"
        )
        assertEquals("xhttp", xhttpParsed.type)
        assertEquals("cdn.example.com", xhttpParsed.host)
        assertEquals("/xhttp", xhttpParsed.path)
        assertEquals("stream-up", xhttpParsed.earlyDataHeaderName)
        assertTrue(parseV2Ray(xhttpParsed.toUriVMessVLESSTrojan(false)).let {
            it.type == "xhttp" && it.host == "cdn.example.com" && it.path == "/xhttp" && it.earlyDataHeaderName == "stream-up"
        })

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

    @Test
    fun mcpSandboxToolRequiresRemoteControlAndRoutesValidAction() {
        val deniedBackend = FakeBackend(remoteControl = false)
        val headers = mapOf("host" to "192.168.1.10:8766", "authorization" to "Bearer secret123")
        val deniedBody = """{"jsonrpc":"2.0","id":11,"method":"tools/call","params":{"name":"run_diagnostic_sandbox","arguments":{"action":"runtime_env"}}}"""
        val deniedResp = DiagnosticMcpProtocol.handle(
            "POST", "/mcp", emptyMap(), headers, "192.168.1.50", 8766, "secret123", deniedBody, deniedBackend
        ) { "<html/>" }
        assertTrue(JSONObject(deniedResp.body).getJSONObject("result").getBoolean("isError"))

        val okBackend = FakeBackend(remoteControl = true)
        val okBody = """{"jsonrpc":"2.0","id":12,"method":"tools/call","params":{"name":"run_diagnostic_sandbox","arguments":{"action":"dns_lookup","host":"cp.cloudflare.com"}}}"""
        val okResp = DiagnosticMcpProtocol.handle(
            "POST", "/mcp", emptyMap(), headers, "192.168.1.50", 8766, "secret123", okBody, okBackend
        ) { "<html/>" }
        val resultJson = JSONObject(okResp.body).getJSONObject("result")
        assertFalse(resultJson.getBoolean("isError"))
        assertTrue(okBackend.actions.contains("sandbox:dns_lookup"))

        val restResp = DiagnosticMcpProtocol.handle(
            "POST", "/api/v1/actions/sandbox", emptyMap(), headers, "192.168.1.50", 8766, "secret123",
            """{"action":"runtime_env"}""", okBackend
        ) { "<html/>" }
        assertEquals(200, restResp.status)
        assertTrue(okBackend.actions.contains("sandbox:runtime_env"))

        val cliResp = DiagnosticMcpProtocol.handle(
            "POST", "/api/v1/cli", emptyMap(), headers, "192.168.1.50", 8766, "secret123",
            """{"command":"status"}""", okBackend
        ) { "<html/>" }
        assertEquals(200, cliResp.status)
        assertTrue(okBackend.actions.contains("cli:status"))

        val mcpCliBody = """{"jsonrpc":"2.0","id":13,"method":"tools/call","params":{"name":"run_cli","arguments":{"command":"events 20"}}}"""
        val mcpCliResp = DiagnosticMcpProtocol.handle(
            "POST", "/mcp", emptyMap(), headers, "192.168.1.50", 8766, "secret123", mcpCliBody, okBackend
        ) { "<html/>" }
        assertFalse(JSONObject(mcpCliResp.body).getJSONObject("result").getBoolean("isError"))
        assertTrue(okBackend.actions.contains("cli:events 20"))
    }

    @Test
    fun lanNanoSocketPrepopulatesHostNameWithoutReverseDnsLookup() {
        val raw = java.net.InetAddress.getByAddress(byteArrayOf(192.toByte(), 168.toByte(), 0, 20))
        val t0 = System.nanoTime()
        val fast = LanNanoHttpdSocket.withoutReverseDns(raw)!!
        val hostName = fast.hostName
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
        assertEquals("192.168.0.20", hostName)
        assertTrue("Expected instant pre-populated hostname (<100ms), got ${elapsedMs}ms", elapsedMs < 100L)
    }

    @Test
    fun lanDiscoveryFiltersVirtualInterfacesAndOmitsTokens() {
        val entries = listOf(
            io.nekohasekai.sagernet.ui.LanProxyAddress.Entry("10.214.252.42", "wlan0"),
            io.nekohasekai.sagernet.ui.LanProxyAddress.Entry("172.19.0.1", "tun0"),
            io.nekohasekai.sagernet.ui.LanProxyAddress.Entry("10.76.41.155", "rmnet_data0"),
            io.nekohasekai.sagernet.ui.LanProxyAddress.Entry("192.168.43.1", "ap0"),
        )
        val filtered = LanDiscoveryService.physicalLanEntries(entries)
        assertEquals(listOf("10.214.252.42", "192.168.43.1"), filtered.map { it.host })

        val json = LanDiscoveryService.buildAnnouncementJson(8766, filtered, "1.7.0-test", "TestTV")
        assertEquals("tunxbox-mcp", json.getString("service"))
        assertEquals(8766, json.getInt("port"))
        val urls = json.getJSONArray("urls")
        assertEquals(
            listOf("http://10.214.252.42:8766", "http://192.168.43.1:8766"),
            (0 until urls.length()).map { urls.getString(it) },
        )
        assertFalse(json.toString().contains("token", ignoreCase = true))
    }

    @Test
    fun subscriptionDefaultsEnableDailyAutoUpdate() {
        val bean = io.nekohasekai.sagernet.database.SubscriptionBean().apply { initializeDefaultValues() }
        assertEquals(true, bean.autoUpdate)
        assertEquals(1440, bean.autoUpdateDelay)
    }
}
