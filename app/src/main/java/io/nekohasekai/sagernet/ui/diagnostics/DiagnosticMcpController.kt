package io.nekohasekai.sagernet.ui.diagnostics

import android.content.Context
import android.net.VpnService as AndroidVpnService
import android.os.Build
import io.nekohasekai.sagernet.BuildConfig
import io.nekohasekai.sagernet.GroupType
import io.nekohasekai.sagernet.Key
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.aidl.ISagerNetService
import io.nekohasekai.sagernet.bg.BaseService
import io.nekohasekai.sagernet.bg.SagerConnection
import io.nekohasekai.sagernet.bg.proto.UrlTest
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.ProfileManager
import io.nekohasekai.sagernet.database.SagerDatabase
import io.nekohasekai.sagernet.fmt.hysteria.HysteriaBean
import io.nekohasekai.sagernet.fmt.v2ray.StandardV2RayBean
import io.nekohasekai.sagernet.group.BoundedConnectionCheck
import io.nekohasekai.sagernet.group.ConnectionTestResult
import io.nekohasekai.sagernet.group.GroupUpdater
import io.nekohasekai.sagernet.group.SubscriptionFailureCategory
import io.nekohasekai.sagernet.group.SubscriptionUpdateJournal
import io.nekohasekai.sagernet.ui.LanProxyAddress
import io.nekohasekai.sagernet.ui.tv.TvAutoFailoverPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import libcore.Libcore
import moe.matsuri.nb4a.utils.SendLog
import org.json.JSONArray
import org.json.JSONObject

/**
 * Singleton coordinator for the local LAN/localhost Diagnostic API & MCP server.
 * Runs in the main process and queries :bg over SagerConnection when needed.
 */
object DiagnosticMcpController {
    private val lock = Any()
    private var server: DiagnosticMcpServer? = null
    private var connection: SagerConnection? = null
    private var appContext: Context? = null

    fun ensureInitialized(context: Context) {
        synchronized(lock) {
            if (appContext == null) {
                appContext = context.applicationContext
            }
            if (connection == null) {
                connection = SagerConnection(SagerConnection.CONNECTION_ID_MAIN_ACTIVITY_BACKGROUND, true).also {
                    it.connect(appContext!!, null)
                }
            }
            if (DiagnosticMcpPreferences.enabled && server == null) {
                startLocked()
            }
        }
    }

    fun start(context: Context): Int? = synchronized(lock) {
        if (appContext == null) appContext = context.applicationContext
        if (connection == null) {
            connection = SagerConnection(SagerConnection.CONNECTION_ID_MAIN_ACTIVITY_BACKGROUND, true).also {
                it.connect(appContext!!, null)
            }
        }
        DiagnosticMcpPreferences.enabled = true
        startLocked()?.boundPort
    }

    fun stop() = synchronized(lock) {
        DiagnosticMcpPreferences.enabled = false
        stopLocked()
    }

    fun restart(context: Context): Int? = synchronized(lock) {
        if (appContext == null) appContext = context.applicationContext
        stopLocked()
        if (DiagnosticMcpPreferences.enabled) startLocked()?.boundPort else null
    }

    fun captureFullSnapshotJson(logLimit: Int = 25): String {
        val backend = BackendImpl()
        return JSONObject().apply {
            put("status", backend.appStatus())
            put("diagnostics", backend.connectionDiagnostics())
            put("activeConnections", backend.activeConnections())
            put("recentLogs", backend.recentLogs(logLimit))
        }.toString(2)
    }

    fun isRunning(): Boolean = synchronized(lock) { server?.isAlive == true }
    fun currentPort(): Int? = synchronized(lock) { server?.takeIf { it.isAlive }?.boundPort }
    fun requestCount(): Int = synchronized(lock) { server?.requestCount ?: 0 }

    fun lanUrls(): List<String> {
        val port = currentPort() ?: return emptyList()
        val entries = LanProxyAddress.find().map { "http://${it.host}:$port" }
        return listOf("http://127.0.0.1:$port") + entries
    }

    private fun startLocked(): DiagnosticMcpServer? {
        if (server?.isAlive == true) return server
        val token = DiagnosticMcpPreferences.token()
        return runCatching {
            DiagnosticMcpServer.startWithPortFallback(
                DiagnosticMcpPreferences.preferredPort,
                token,
                BackendImpl()
            ).also {
                server = it
                DiagnosticTimeline.record("MCP_SERVER", "STARTED", detail = "port=${it.boundPort}", process = "ui")
            }
        }.getOrNull()
    }

    private fun stopLocked() {
        server?.let {
            runCatching { it.stop() }
            DiagnosticTimeline.record("MCP_SERVER", "STOPPED", detail = "port=${it.boundPort}", process = "ui")
        }
        server = null
    }

    private fun service(): ISagerNetService? = synchronized(lock) { connection?.service }

    private class BackendImpl : DiagnosticMcpProtocol.Backend {
        override fun isRemoteControlAllowed(): Boolean = DiagnosticMcpPreferences.allowRemoteControl

        override fun appStatus(): JSONObject {
            val svc = service()
            val bgState = runCatching { svc?.let { BaseService.State.values()[it.state] } }.getOrNull() ?: DataStore.serviceState
            val bgSnapshot = runCatching { svc?.diagnosticSnapshotJson?.let { JSONObject(it) } }.getOrNull()
            val selectedEntity = runCatching { ProfileManager.getProfile(DataStore.selectedProxy) }.getOrNull()
            val activeEntity = runCatching { ProfileManager.getProfile(DataStore.currentProfile) }.getOrNull()
            return JSONObject().apply {
                put("app", "TunXBox")
                put("versionName", BuildConfig.VERSION_NAME)
                put("versionCode", BuildConfig.VERSION_CODE)
                put("commit", BuildConfig.BUILD_COMMIT)
                put("flavor", BuildConfig.FLAVOR)
                put("buildType", BuildConfig.BUILD_TYPE)
                put("coreSourceCommit", BuildConfig.CORE_SOURCE_COMMIT)
                put("singBoxVersion", runCatching { Libcore.versionBox() }.getOrDefault("unavailable"))
                put("androidApi", Build.VERSION.SDK_INT)
                put("abis", JSONArray(Build.SUPPORTED_ABIS.toList()))
                put("vpnState", bgState.name)
                put("serviceMode", DataStore.serviceMode)
                put("selectedProfile", selectedEntity?.let(::sanitizedProfile) ?: JSONObject.NULL)
                put("activeProfile", activeEntity?.let(::sanitizedProfile) ?: JSONObject.NULL)
                put("underlyingNetworkPresent", SagerNet.underlyingNetwork != null)
                put("bgSnapshot", bgSnapshot ?: JSONObject.NULL)
                put("lanProxyAddresses", JSONArray(LanProxyAddress.find().map { "${it.host}:${DataStore.mixedPort} (${it.interfaceName})" }))
                put("settings", JSONObject().apply {
                    put("mixedPort", DataStore.mixedPort)
                    put("allowLanAccess", DataStore.allowAccess)
                    put("bypassLan", DataStore.bypassLan)
                    put("mtu", DataStore.mtu)
                    put("ipv6Mode", DataStore.ipv6Mode)
                    put("tunImplementation", DataStore.tunImplementation)
                    put("enableFakeDns", DataStore.enableFakeDns)
                    put("enableDnsRouting", DataStore.enableDnsRouting)
                    put("logLevel", DataStore.logLevel)
                    put("autoFailoverEnabled", TvAutoFailoverPreferences.enabled)
                    put("autoFailoverOrder", JSONArray(TvAutoFailoverPreferences.fallbackOrder))
                    put("mcpPort", currentPort() ?: -1)
                    put("mcpRemoteControl", DiagnosticMcpPreferences.allowRemoteControl)
                })
            }
        }

        override fun connectionDiagnostics(): JSONObject {
            val targetId = if (DataStore.serviceState.connected) DataStore.currentProfile else DataStore.selectedProxy
            val latest = ConnectionDiagnosticJournal.read(targetId)
            val svc = service()
            val bgSnapshot = runCatching { svc?.diagnosticSnapshotJson?.let { JSONObject(it) } }.getOrNull()
            return JSONObject().apply {
                put("profileId", targetId)
                put("latestDiagnostic", latest?.let { JSONObject(it.encode()) } ?: JSONObject.NULL)
                put("bgSnapshot", bgSnapshot ?: JSONObject.NULL)
                put("timeline", DiagnosticTimeline.toJsonArray())
            }
        }

        override fun timeline(): JSONArray = DiagnosticTimeline.toJsonArray()

        override fun activeConnections(): JSONObject {
            val svc = service() ?: return JSONObject().put("running", false).put("error", "Service binder unavailable")
            val raw = runCatching { svc.diagnosticSnapshotJson }.getOrNull() ?: return JSONObject().put("running", false)
            val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return JSONObject().put("running", false)
            val core = obj.optJSONObject("core") ?: JSONObject().put("running", false)
            return core.put("serviceState", obj.optString("state", "Unknown"))
        }

        override fun recentLogs(maxLines: Int): JSONArray {
            val out = JSONArray()
            val svc = service()
            val coreArr = runCatching { svc?.getRecentCoreLogsJson(maxLines)?.let { JSONArray(it) } }.getOrNull()
            if (coreArr != null) {
                for (i in 0 until coreArr.length()) {
                    val item = coreArr.optJSONObject(i) ?: continue
                    out.put(JSONObject()
                        .put("source", "core")
                        .put("timeMs", item.optLong("timeMs", 0L))
                        .put("level", item.optInt("level", 0))
                        .put("message", DiagnosticLogRedactor.redactLine(item.optString("message", ""))))
                }
            }
            val nekoTail = runCatching { String(SendLog.getNekoLog(64 * 1024), Charsets.UTF_8) }.getOrDefault("")
            if (nekoTail.isNotBlank()) {
                nekoTail.lineSequence()
                    .filter { it.isNotBlank() }
                    .toList()
                    .takeLast(maxLines)
                    .forEach { line ->
                        out.put(JSONObject()
                            .put("source", "neko.log")
                            .put("message", DiagnosticLogRedactor.redactLine(line)))
                    }
            }
            return out
        }

        override fun profilesAndGroups(): JSONObject {
            val groups = SagerDatabase.groupDao.allGroups()
            val profiles = SagerDatabase.proxyDao.getAll()
            val groupArray = JSONArray()
            groups.forEach { g ->
                groupArray.put(JSONObject()
                    .put("id", g.id)
                    .put("name", g.displayName())
                    .put("isSubscription", g.type == GroupType.SUBSCRIPTION)
                    .put("order", g.order)
                    .put("selected", g.id == DataStore.selectedGroup))
            }
            val profileArray = JSONArray()
            profiles.forEach { p ->
                profileArray.put(sanitizedProfile(p))
            }
            return JSONObject()
                .put("selectedGroupId", DataStore.selectedGroup)
                .put("selectedProfileId", DataStore.selectedProxy)
                .put("activeProfileId", DataStore.currentProfile)
                .put("autoFailoverEnabled", TvAutoFailoverPreferences.enabled)
                .put("autoFailoverOrder", JSONArray(TvAutoFailoverPreferences.fallbackOrder))
                .put("groups", groupArray)
                .put("profiles", profileArray)
        }

        override fun subscriptionDiagnostics(): JSONArray {
            val out = JSONArray()
            SagerDatabase.groupDao.allGroups()
                .filter { it.type == GroupType.SUBSCRIPTION }
                .forEach { group ->
                    val record = SubscriptionUpdateJournal.read(group.id)
                    out.put(JSONObject().apply {
                        put("groupId", group.id)
                        put("name", group.displayName())
                        put("lastUpdated", group.subscription?.lastUpdated ?: 0)
                        if (record != null) {
                            put("outcome", record.outcome.name)
                            put("stage", record.stage.name)
                            put("attemptedAt", record.attemptedAt)
                            put("durationMs", record.durationMs)
                            put("category", record.category?.code ?: "OK")
                            put("profileCount", record.profiles)
                        }
                    })
                }
            return out
        }

        override fun runUrlTest(profileId: Long?): JSONObject {
            val svc = service()
            if (profileId == null && DataStore.serviceState.connected && svc != null) {
                val decoded = ConnectionTestResult.decode(svc.testConnectionReport())
                return JSONObject().apply {
                    put("mode", "active_tunnel")
                    put("profileId", decoded?.profileId ?: DataStore.currentProfile)
                    put("available", decoded?.available ?: false)
                    put("elapsedMs", decoded?.elapsedMs ?: -1)
                    put("category", decoded?.category?.code ?: "OK")
                }
            }
            val targetId = profileId ?: DataStore.selectedProxy
            val entity = ProfileManager.getProfile(targetId) ?: error("Profile not found: $targetId")
            val result = runBlocking(Dispatchers.IO) {
                BoundedConnectionCheck.shared.check(entity.id) {
                    val start = System.currentTimeMillis()
                    try {
                        val elapsed = runBlocking { UrlTest().doTest(entity) }
                        ConnectionTestResult(entity.id, start, elapsed)
                    } catch (e: Exception) {
                        ConnectionTestResult(entity.id, start, -1, SubscriptionFailureCategory.fromThrowable(e))
                    }
                }
            }
            io.nekohasekai.sagernet.ui.tv.ProfileQualityStore.recordProbeResult(
                profileId = entity.id,
                available = result.available,
                latencyMs = result.elapsedMs,
                failureCategory = result.category?.name,
            )
            return JSONObject().apply {
                put("mode", "isolated_profile")
                put("profileId", result.profileId)
                put("available", result.available)
                put("elapsedMs", result.elapsedMs)
                put("category", result.category?.code ?: "OK")
            }
        }

        override fun runExtendedDiagnostics(profileId: Long?): JSONObject {
            val ctx = appContext ?: error("App context unavailable")
            val targetId = profileId ?: if (DataStore.serviceState.connected) DataStore.currentProfile else DataStore.selectedProxy
            val entity = ProfileManager.getProfile(targetId) ?: error("Profile not found: $targetId")
            val report = runBlocking(Dispatchers.IO) {
                withTimeout(ExtendedConnectionDiagnostics.LIMIT_MS + 2000L) {
                    ExtendedConnectionDiagnostics.run(ctx, entity) {}
                }
            }
            val steps = JSONArray()
            report.steps.forEach { s ->
                steps.put(JSONObject()
                    .put("stage", s.stage)
                    .put("outcome", s.outcome)
                    .put("durationMs", s.durationMs)
                    .put("category", s.category?.code ?: JSONObject.NULL)
                    .put("tlsEvidence", s.evidence?.name ?: JSONObject.NULL))
            }
            return JSONObject().apply {
                put("profileId", report.profile)
                put("network", report.network)
                put("resolvedIpv4", report.ipv4)
                put("resolvedIpv6", report.ipv6)
                put("sniConfigured", report.sni)
                put("alpnConfigured", report.alpn)
                put("customCa", report.customCa)
                put("ech", report.ech)
                put("allowInsecure", report.insecure)
                put("reality", report.reality)
                put("chainLength", report.chainLength)
                put("steps", steps)
                put("summaryText", report.text(ctx))
            }
        }

        override fun selectProfile(profileId: Long, reload: Boolean): JSONObject {
            val entity = ProfileManager.getProfile(profileId) ?: error("Profile not found: $profileId")
            DataStore.selectedProxy = entity.id
            DataStore.selectedGroup = entity.groupId
            DiagnosticTimeline.record("MCP_CONTROL", "SELECT_PROFILE", entity.id, "reload=$reload", process = "ui")
            if (reload && DataStore.serviceState.started) {
                SagerNet.reloadService()
            }
            return JSONObject().put("selectedProfileId", entity.id).put("reloaded", reload && DataStore.serviceState.started)
        }

        override fun controlVpn(action: String): JSONObject {
            val ctx = appContext ?: error("App context unavailable")
            when (action) {
                "start" -> {
                    if (DataStore.serviceMode == Key.MODE_VPN && AndroidVpnService.prepare(ctx) != null) {
                        return JSONObject().put("started", false).put("error", "vpn_permission_required")
                    }
                    SagerNet.startService()
                }
                "stop" -> SagerNet.stopService()
                "reload" -> SagerNet.reloadService()
                "reset_connections" -> service()?.resetUpstreamConnections() ?: Libcore.resetAllConnections(true)
            }
            DiagnosticTimeline.record("MCP_CONTROL", action.uppercase(), DataStore.selectedProxy, "via local MCP/API", process = "ui")
            return JSONObject().put("action", action).put("accepted", true).put("serviceState", DataStore.serviceState.name)
        }

        override fun updateSubscription(groupId: Long): JSONObject {
            val group = SagerDatabase.groupDao.getById(groupId) ?: error("Group not found: $groupId")
            require(group.type == GroupType.SUBSCRIPTION) { "Group $groupId is not a subscription" }
            val ok = runBlocking(Dispatchers.IO) {
                GroupUpdater.executeUpdate(group, byUser = false, userInterface = null, throwOnFailure = true)
            }
            return JSONObject().put("groupId", groupId).put("updated", ok)
        }

        private fun sanitizedProfile(entity: io.nekohasekai.sagernet.database.ProxyEntity): JSONObject {
            val bean = runCatching { entity.requireBean() }.getOrNull()
            val v2 = bean as? StandardV2RayBean
            val hy = bean as? HysteriaBean
            return JSONObject().apply {
                put("id", entity.id)
                put("groupId", entity.groupId)
                put("name", entity.displayName())
                put("type", entity.displayType())
                put("status", entity.status)
                put("pingMs", entity.ping)
                put("selected", entity.id == DataStore.selectedProxy)
                put("active", entity.id == DataStore.currentProfile && DataStore.serviceState.connected)
                put("transport", v2?.type ?: if (hy != null && hy.protocol == HysteriaBean.PROTOCOL_UDP) "quic" else "unknown")
                put("security", when {
                    !v2?.realityPubKey.isNullOrBlank() -> "reality"
                    v2 != null -> v2.security.ifBlank { "none" }
                    hy != null -> "tls"
                    else -> "unknown"
                })
                put("sniConfigured", !v2?.sni.isNullOrBlank() || !hy?.sni.isNullOrBlank())
                put("allowInsecure", v2?.allowInsecure == true || hy?.allowInsecure == true)
                io.nekohasekai.sagernet.ui.tv.ProfileQualityStore.read(entity.id)?.let { q ->
                    put("qualityStats", JSONObject().apply {
                        put("score", io.nekohasekai.sagernet.ui.tv.TvProfileQualityScorer.score(q, entity.ping, entity.status, System.currentTimeMillis()))
                        put("checksPassed", q.checksPassed)
                        put("checksTotal", q.checksTotal)
                        put("ewmaRttMs", q.ewmaRttMs)
                        put("dropCount", q.dropCount)
                        put("totalConnectedMs", q.totalConnectedMs)
                        put("ewmaRxBps", q.ewmaRxBps)
                        put("peakRxBps", q.peakRxBps)
                    })
                }
            }
        }
    }
}
