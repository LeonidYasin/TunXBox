package io.nekohasekai.sagernet.ui.diagnostics

import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.ui.StartupApplicationShadow
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = SagerNet::class, shadows = [StartupApplicationShadow::class, LogsTestShadow::class], sdk = [28])
class DiagnosticCliEngineTest {

    private class MemoryScriptStore : DiagnosticCliEngine.ScriptStore {
        private val map = LinkedHashMap<String, String>()
        override fun listNames(): List<String> = map.keys.sorted()
        override fun get(name: String): String? = map[name]
        override fun save(name: String, body: String) {
            map[name] = body
        }
        override fun delete(name: String): Boolean = map.remove(name) != null
    }

    private class StubCliBackend : DiagnosticMcpProtocol.Backend {
        val log = mutableListOf<String>()
        override fun isRemoteControlAllowed() = true
        override fun appStatus() = JSONObject().put("app", "TunXBox").put("vpnState", "Connected")
        override fun connectionDiagnostics() = JSONObject().put("ok", true)
        override fun timeline() = JSONArray()
        override fun activeConnections() = JSONObject().put("activeCount", 0)
        override fun recentLogs(maxLines: Int, source: String) =
            JSONArray().put(JSONObject().put("source", source).put("message", "line1"))
        override fun profilesAndGroups() = JSONObject()
            .put("profiles", JSONArray().put(JSONObject().put("id", 34L).put("groupId", 3L)))
        override fun subscriptionDiagnostics() = JSONArray()
        override fun runUrlTest(profileId: Long?): JSONObject {
            log += "test:$profileId"
            return JSONObject().put("available", true).put("elapsedMs", 88)
        }
        override fun runExtendedDiagnostics(profileId: Long?) = JSONObject().put("profileId", profileId ?: 0L)
        override fun selectProfile(profileId: Long, reload: Boolean): JSONObject {
            log += "select:$profileId:$reload"
            return JSONObject().put("selectedProfileId", profileId)
        }
        override fun controlVpn(action: String): JSONObject {
            log += "vpn:$action"
            return JSONObject().put("action", action).put("accepted", true)
        }
        override fun updateSubscription(groupId: Long) = JSONObject().put("groupId", groupId)
        override fun getUiState() = JSONObject().put("uiMode", "tv")
        override fun captureUiScreenshot() = JSONObject().put("width", 1280).put("_mcp_image_base64", "abc")
        override fun getByeDpiStatus() = JSONObject().put("defaultStandalonePresetId", "tls_split")
        override fun getProfileDetails(profileId: Long) = JSONObject().put("id", profileId)
        override fun performUiAction(action: String, arg: String?, index: Int): JSONObject {
            log += "ui:$action:$arg:$index"
            return JSONObject().put("accepted", true)
        }
        override fun createByeDpiStandalone(groupId: Long?, presetId: String?, select: Boolean, connect: Boolean) =
            JSONObject().put("profileId", 85L)
        override fun configureProfileByeDpi(profileId: Long, mode: String, reload: Boolean): JSONObject {
            log += "byedpi_set:$profileId:$mode:$reload"
            return JSONObject().put("profileId", profileId).put("mode", mode)
        }
        override fun tuneByeDpiProfile(profileId: Long?, groupId: Long?, quickMode: Boolean) =
            JSONObject().put("chosenModeOrPresetId", "tls_split")
        override fun runGroupQualityCheck(groupId: Long?, profileId: Long?, measureSpeed: Boolean) =
            JSONObject().put("ok", true)
        override fun configureAutoFailover(
            enabled: Boolean?,
            profileIds: List<Long>?,
            useRecommendedOrder: Boolean,
            smartRanking: Boolean?,
            rerankNow: Boolean,
        ) = JSONObject().put("enabled", enabled ?: true)
        override fun configureTvOverlay(mode: String?, testBanner: Boolean, durationSeconds: Int?) =
            JSONObject().put("mode", mode ?: "all")
        override fun updateRuntimeSettings(settings: JSONObject) = settings
        override fun manageProfile(action: String, args: JSONObject) = JSONObject().put("action", action)
        override fun uploadApkUpdate(args: JSONObject) = JSONObject().put("ok", true)
        override fun runDiagnosticSandbox(args: JSONObject): JSONObject {
            log += "sandbox:${args.optString("action")}"
            return JSONObject().put("action", args.optString("action")).put("ok", true)
        }
        override fun runCli(args: JSONObject) = DiagnosticCliEngine.execute(this, args)
    }

    @Test
    fun `tokenize handles quotes escapes and comments cleanly`() {
        assertEquals(
            listOf("byedpi", "probe", "--args", "-r 1+s -s 1+s", "https://example.com"),
            DiagnosticCliEngine.tokenize("""byedpi probe --args "-r 1+s -s 1+s" https://example.com"""),
        )
        assertTrue(DiagnosticCliEngine.tokenize("   # comment line").isEmpty())
    }

    @Test
    fun `multiline scripts support variables repeat saved scripts and stop on error`() {
        val backend = StubCliBackend()
        val store = MemoryScriptStore()

        val saveRes = DiagnosticCliEngine.execute(
            backend,
            JSONObject().put(
                "script",
                """
                # Set target profile and save reusable script
                PID=34
                profile select ${'$'}PID
                repeat 2 test ${'$'}PID
                script save quick_probe "dns cp.cloudflare.com\nbyedpi set 34 tls_split"
                script run quick_probe
                """.trimIndent(),
            ),
            scriptStore = store,
        )

        assertTrue(saveRes.optString("output"), saveRes.getBoolean("ok"))
        assertEquals(0, saveRes.getInt("exitCode"))
        assertTrue(backend.log.contains("select:34:true"))
        assertEquals(2, backend.log.count { it == "test:34" })
        assertTrue(backend.log.contains("sandbox:dns_lookup"))
        assertTrue(backend.log.contains("byedpi_set:34:tls_split:true"))
        assertEquals(listOf("quick_probe"), store.listNames())

        val failRes = DiagnosticCliEngine.execute(
            backend,
            JSONObject()
                .put("script", "unknown_cmd\nstatus")
                .put("stop_on_error", true),
            scriptStore = store,
        )
        assertFalse(failRes.getBoolean("ok"))
        assertEquals(1, failRes.getInt("linesExecuted"))
    }
}
