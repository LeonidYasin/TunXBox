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
import io.nekohasekai.sagernet.bg.proto.SpeedTestInstance
import io.nekohasekai.sagernet.bg.proto.UrlTest
import io.nekohasekai.sagernet.byedpi.ByeDpiAutoTuner
import io.nekohasekai.sagernet.byedpi.ByeDpiPresets
import io.nekohasekai.sagernet.byedpi.ByeDpiProfileStore
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.GroupManager
import io.nekohasekai.sagernet.database.ProfileManager
import io.nekohasekai.sagernet.database.RuleEntity
import io.nekohasekai.sagernet.database.SagerDatabase
import io.nekohasekai.sagernet.database.SubscriptionBean
import io.nekohasekai.sagernet.fmt.buildConfig
import io.nekohasekai.sagernet.fmt.hysteria.HysteriaBean
import io.nekohasekai.sagernet.fmt.v2ray.StandardV2RayBean
import io.nekohasekai.sagernet.group.BoundedConnectionCheck
import io.nekohasekai.sagernet.group.ConnectionTestResult
import io.nekohasekai.sagernet.group.GroupUpdater
import io.nekohasekai.sagernet.group.SubscriptionFailureCategory
import io.nekohasekai.sagernet.group.SubscriptionUpdateJournal
import io.nekohasekai.sagernet.ktx.parseProxies
import io.nekohasekai.sagernet.ktx.runOnDefaultDispatcher
import io.nekohasekai.sagernet.ui.LanProxyAddress
import io.nekohasekai.sagernet.ui.tv.ProfileQualityBackgroundManager
import io.nekohasekai.sagernet.ui.tv.ProfileQualityStore
import io.nekohasekai.sagernet.ui.tv.TvAutoFailoverPolicy
import io.nekohasekai.sagernet.ui.tv.TvAutoFailoverPreferences
import io.nekohasekai.sagernet.ui.tv.TvOverlayMode
import io.nekohasekai.sagernet.ui.tv.TvOverlayPreferences
import io.nekohasekai.sagernet.ui.tv.TvProfileQualityScorer
import io.nekohasekai.sagernet.ui.tv.TvStatusOverlayManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import libcore.Libcore
import moe.matsuri.nb4a.utils.SendLog
import org.json.JSONArray
import org.json.JSONObject

/**
 * Singleton coordinator for the local LAN/localhost Diagnostic API & MCP server.
 * Runs in the main UI process while UI is alive (so UI telemetry/screenshots stay available)
 * and transparently fails over to `:bg` if Android kills the UI process under memory pressure.
 */
object DiagnosticMcpController {
    private val lock = Any()
    private val probeLock = DiagnosticSandboxRunner.sharedProbeLock
    private var server: DiagnosticMcpServer? = null
    private var discovery: LanDiscoveryService? = null
    private var connection: SagerConnection? = null
    private var appContext: Context? = null

    private fun isBgProcess(): Boolean =
        runCatching { SagerNet.application.isBgProcess }.getOrDefault(false)

    private fun processTag(): String = if (isBgProcess()) "bg" else "ui"

    private val uiServiceCallback = object : SagerConnection.Callback {
        override fun stateChanged(state: BaseService.State, profileName: String?, msg: String?) {}

        override fun onServiceConnected(service: ISagerNetService) {
            if (!DiagnosticMcpPreferences.enabled || isBgProcess()) return
            runOnDefaultDispatcher {
                val handedOffPort = runCatching { service.handOffDiagnosticMcpToUi() }.getOrDefault(0)
                synchronized(lock) {
                    if (DiagnosticMcpPreferences.enabled && server?.isAlive != true) {
                        startLocked(
                            bindRetryMs = if (handedOffPort > 0) DiagnosticMcpHandoffPolicy.DEFAULT_HANDOFF_WAIT_MS else 0L
                        )
                    }
                }
            }
        }
    }

    fun ensureInitialized(context: Context, bindRetryMs: Long = 0L) {
        val bgProcess = isBgProcess()
        synchronized(lock) {
            if (appContext == null) {
                appContext = context.applicationContext
            }
            if (bgProcess) {
                if (DiagnosticMcpPreferences.enabled && server?.isAlive != true) {
                    startLocked(bindRetryMs)
                }
                return
            }
            if (connection == null) {
                connection = SagerConnection(SagerConnection.CONNECTION_ID_MAIN_ACTIVITY_BACKGROUND, true).also {
                    it.connect(appContext!!, uiServiceCallback)
                }
            }
        }
        if (DiagnosticMcpHandoffPolicy.shouldUiWaitBeforeDirectStart(DiagnosticMcpPreferences.enabled, bgProcess)) {
            runOnDefaultDispatcher {
                delay(450L)
                synchronized(lock) {
                    if (DiagnosticMcpPreferences.enabled && server?.isAlive != true) {
                        val handedOffPort = runCatching { service()?.handOffDiagnosticMcpToUi() ?: 0 }.getOrDefault(0)
                        startLocked(
                            bindRetryMs = if (handedOffPort > 0) {
                                DiagnosticMcpHandoffPolicy.DEFAULT_HANDOFF_WAIT_MS
                            } else {
                                bindRetryMs
                            }
                        )
                    }
                }
            }
        }
    }

    fun start(context: Context): Int? = synchronized(lock) {
        if (appContext == null) appContext = context.applicationContext
        val bgProcess = isBgProcess()
        if (!bgProcess && connection == null) {
            connection = SagerConnection(SagerConnection.CONNECTION_ID_MAIN_ACTIVITY_BACKGROUND, true).also {
                it.connect(appContext!!, uiServiceCallback)
            }
        }
        DiagnosticMcpPreferences.enabled = true
        val handedOffPort = if (!bgProcess) {
            runCatching { connection?.service?.handOffDiagnosticMcpToUi() ?: 0 }.getOrDefault(0)
        } else {
            0
        }
        startLocked(
            bindRetryMs = if (handedOffPort > 0) DiagnosticMcpHandoffPolicy.DEFAULT_HANDOFF_WAIT_MS else 0L
        )?.boundPort
    }

    fun stop() {
        val svc = synchronized(lock) {
            DiagnosticMcpPreferences.enabled = false
            stopLocked()
            connection?.service
        }
        if (!isBgProcess()) {
            runCatching { svc?.stopDiagnosticMcp() }
        }
    }

    /**
     * Stops this process's HTTP/MCP server during UI<->:bg handoff or service shutdown
     * without disabling the persistent user preference.
     */
    fun stopForProcessHandoff() = synchronized(lock) {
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
        val entries = LanDiscoveryService.findPhysicalLanEntries().map { "http://${it.host}:$port" }
        return listOf("http://127.0.0.1:$port") + entries
    }

    private fun startLocked(bindRetryMs: Long = 0L): DiagnosticMcpServer? {
        if (server?.isAlive == true) return server
        val token = DiagnosticMcpPreferences.token()
        return runCatching {
            DiagnosticMcpServer.startWithPortFallback(
                DiagnosticMcpPreferences.preferredPort,
                token,
                backend,
                bindWaitTimeoutMs = bindRetryMs,
            ).also {
                server = it
                appContext?.let { ctx ->
                    discovery?.stop()
                    discovery = LanDiscoveryService(ctx, it.boundPort).apply { start() }
                }
                DiagnosticTimeline.record("MCP_SERVER", "STARTED", detail = "port=${it.boundPort}", process = processTag())
            }
        }.getOrNull()
    }

    private fun stopLocked() {
        runCatching { discovery?.stop() }
        discovery = null
        server?.let {
            runCatching { it.stop() }
            DiagnosticTimeline.record("MCP_SERVER", "STOPPED", detail = "port=${it.boundPort}", process = processTag())
        }
        server = null
    }

    private fun service(): ISagerNetService? {
        if (isBgProcess()) {
            DataStore.baseService?.data?.binder?.let { return it }
        }
        return synchronized(lock) { connection?.service }
    }

    private val backend = BackendImpl()

    fun executeCli(args: JSONObject): JSONObject = DiagnosticCliEngine.execute(backend, args)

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
                put("lanProxyAddresses", JSONArray(LanDiscoveryService.findPhysicalLanEntries().map { "${it.host}:${DataStore.mixedPort} (${it.interfaceName})" }))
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
                    put("autoFailoverSmartRanking", TvAutoFailoverPreferences.smartRankingEnabled)
                    put("autoFailoverOrder", JSONArray(TvAutoFailoverPreferences.fallbackOrder))
                    put("tvOverlayMode", TvOverlayPreferences.mode.id)
                    put("tvOverlayDurationSeconds", TvOverlayPreferences.durationSeconds)
                    put("ruProtection", DataStore.ruProtection)
                    put("globalExitProxyEnabled", DataStore.globalExitProxyEnabled)
                    put("globalExitProxyId", DataStore.globalExitProxy)
                    put("appMonitorEnabled", DataStore.appMonitorEnabled)
                    put("appMonitorAutoExcludeRu", DataStore.appMonitorAutoExcludeRu)
                    put("canRequestPackageInstalls", io.nekohasekai.sagernet.ui.update.GitHubUpdater(SagerNet.application).canInstall())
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

        override fun recentLogs(maxLines: Int, source: String): JSONArray {
            val out = JSONArray()
            val normalized = source.trim().lowercase()
            val includeAll = normalized.isBlank() || normalized == "all"
            if (includeAll || normalized == "crash" || normalized == "crashes") {
                val crashLines = runCatching {
                    io.nekohasekai.sagernet.utils.CrashHandler.readCrashLines(maxLines)
                }.getOrDefault(emptyList())
                crashLines.forEach { line ->
                    out.put(JSONObject()
                        .put("source", "crash")
                        .put("message", DiagnosticLogRedactor.redactLine(line)))
                }
            }
            if (includeAll || normalized == "core") {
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
            }
            if (includeAll || normalized == "neko" || normalized == "neko.log" || normalized == "app") {
                val nekoTail = runCatching {
                    val file = java.io.File(SagerNet.application.cacheDir, "neko.log")
                    if (file.isFile) String(SendLog.getNekoLog(64 * 1024), Charsets.UTF_8) else ""
                }.getOrDefault("")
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
            }
            if (includeAll || normalized == "byedpi") {
                val directLines = DiagnosticTimeline.readByeDpiLogLines(maxLines)
                val merged = if (directLines.isNotEmpty()) {
                    directLines
                } else {
                    val nekoTail = runCatching {
                        val file = java.io.File(SagerNet.application.cacheDir, "neko.log")
                        if (file.isFile) String(SendLog.getNekoLog(64 * 1024), Charsets.UTF_8) else ""
                    }.getOrDefault("")
                    nekoTail.lineSequence()
                        .filter { it.contains("[libbyedpi]") || it.contains("ByeDPI", ignoreCase = true) }
                        .map { DiagnosticLogRedactor.redactLine(it) }
                        .toList()
                        .takeLast(maxLines)
                }
                merged.forEach { line ->
                    out.put(JSONObject()
                        .put("source", "byedpi")
                        .put("message", line))
                }
            }
            if (normalized == "events") {
                val events = DiagnosticTimeline.readSince(0L, maxLines, null)
                events.forEach { ev ->
                    out.put(ev.toJson().put("source", "events").put(
                        "message",
                        "${ev.process}:${ev.stage}:${ev.code} p=${ev.profileId} ${ev.detail}".trim(),
                    ))
                }
            }
            if (includeAll || normalized == "timeline") {
                val events = DiagnosticTimeline.toJsonArray()
                val start = maxOf(0, events.length() - maxLines)
                for (i in start until events.length()) {
                    val ev = events.optJSONObject(i) ?: continue
                    out.put(JSONObject()
                        .put("source", "timeline")
                        .put("timeMs", ev.optLong("at", 0L))
                        .put("message", DiagnosticLogRedactor.redactLine(
                            "${ev.optString("stage")}:${ev.optString("code")} p=${ev.optLong("profileId", 0L)} ${ev.optString("detail")}".trim()
                        )))
                }
            }
            if (includeAll || normalized == "logcat" || normalized == "app") {
                val logcatLines = readAppLogcatLines(maxLines.coerceIn(1, 300))
                logcatLines.forEach { line ->
                    out.put(JSONObject()
                        .put("source", "logcat")
                        .put("message", DiagnosticLogRedactor.redactLine(line)))
                }
            }
            return out
        }

        private fun readAppLogcatLines(maxLines: Int): List<String> = runCatching {
            val baseCmd = arrayOf("logcat", "-d", "-v", "time", "-t", maxLines.toString())
            val cmds = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                listOf(baseCmd + "--uid=${android.os.Process.myUid()}", baseCmd)
            } else {
                listOf(baseCmd)
            }
            for (cmd in cmds) {
                val proc = ProcessBuilder(*cmd).redirectErrorStream(true).start()
                val lines = proc.inputStream.bufferedReader().use { it.readLines() }
                val exit = proc.waitFor()
                if (exit == 0 && lines.none { it.startsWith("Usage: logcat") }) {
                    return@runCatching lines
                        .filter { it.isNotBlank() && !it.startsWith("--------- ") }
                        .takeLast(maxLines)
                }
            }
            emptyList()
        }.getOrDefault(emptyList())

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
                .put("autoFailoverSmartRanking", TvAutoFailoverPreferences.smartRankingEnabled)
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
                        put("autoUpdate", group.subscription?.autoUpdate ?: false)
                        put("autoUpdateDelayMinutes", group.subscription?.autoUpdateDelay ?: 1440)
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
            val result = synchronized(probeLock) {
                runBlocking(Dispatchers.IO) {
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
            }
            ProfileQualityStore.recordProbeResult(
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
            val report = synchronized(probeLock) {
                runBlocking(Dispatchers.IO) {
                    withTimeout(ExtendedConnectionDiagnostics.LIMIT_MS + 2000L) {
                        ExtendedConnectionDiagnostics.run(ctx, entity) {}
                    }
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

        override fun updateSubscription(groupId: Long): JSONObject =
            configureSubscription(groupId, autoUpdate = null, autoUpdateDelayMinutes = null, fetchNow = true)

        override fun configureSubscription(
            groupId: Long,
            autoUpdate: Boolean?,
            autoUpdateDelayMinutes: Int?,
            fetchNow: Boolean,
        ): JSONObject {
            val group = SagerDatabase.groupDao.getById(groupId) ?: error("Group not found: $groupId")
            require(group.type == GroupType.SUBSCRIPTION) { "Group $groupId is not a subscription" }
            if (autoUpdate != null || autoUpdateDelayMinutes != null) {
                runBlocking(Dispatchers.IO) {
                    val bean = group.subscription ?: SubscriptionBean()
                    autoUpdate?.let { bean.autoUpdate = it }
                    autoUpdateDelayMinutes?.let { bean.autoUpdateDelay = it.coerceIn(15, 10_080) }
                    group.subscription = bean
                    GroupManager.updateGroup(group)
                }
            }
            val updated = if (fetchNow) {
                runBlocking(Dispatchers.IO) {
                    GroupUpdater.executeUpdate(group, byUser = false, userInterface = null, throwOnFailure = true)
                }
            } else {
                false
            }
            val latest = runCatching { SagerDatabase.groupDao.getById(groupId) }.getOrNull() ?: group
            return JSONObject()
                .put("groupId", groupId)
                .put("updated", updated)
                .put("autoUpdate", latest.subscription?.autoUpdate ?: false)
                .put("autoUpdateDelayMinutes", latest.subscription?.autoUpdateDelay ?: 1440)
        }

        override fun getUiState(): JSONObject {
            val ctx = appContext ?: error("App context unavailable")
            return DiagnosticUiBridge.getUiState(ctx)
        }

        override fun captureUiScreenshot(): JSONObject {
            val ctx = appContext ?: error("App context unavailable")
            return DiagnosticUiBridge.captureScreenshot(ctx)
        }

        override fun getByeDpiStatus(): JSONObject {
            val presets = JSONArray()
            ByeDpiPresets.PRESETS.forEach { p ->
                presets.put(
                    JSONObject()
                        .put("id", p.id)
                        .put("label", p.localizedLabel(appContext))
                        .put("shortLabel", p.localizedShortLabel(appContext))
                        .put("summary", p.localizedSummary(appContext))
                        .put("args", JSONArray(p.args))
                )
            }
            val profiles = SagerDatabase.proxyDao.getAll()
            val standalone = profiles.firstOrNull {
                ByeDpiPresets.isStandaloneByeDpiBean(runCatching { it.requireBean() }.getOrNull())
            }
            val configured = JSONArray()
            profiles.forEach { p ->
                val bean = runCatching { p.requireBean() }.getOrNull()
                val cfg = ByeDpiProfileStore.getConfig(p.id)
                val effective = ByeDpiProfileStore.resolveEffectivePreset(p, bean)
                if (cfg.mode != ByeDpiPresets.MODE_OFF || effective != null || ByeDpiPresets.isStandaloneByeDpiBean(bean)) {
                    configured.put(
                        JSONObject()
                            .put("profileId", p.id)
                            .put("name", p.displayName())
                            .put("standalone", ByeDpiPresets.isStandaloneByeDpiBean(bean))
                            .put("mode", cfg.mode)
                            .put("autoPickedPresetId", cfg.autoPickedPresetId ?: JSONObject.NULL)
                            .put("chosenSpeedBps", cfg.chosenSpeedBps)
                            .put("effectivePresetId", effective?.id ?: JSONObject.NULL)
                    )
                }
            }
            return JSONObject()
                .put("defaultStandalonePresetId", ByeDpiPresets.DEFAULT_STANDALONE_PRESET_ID)
                .put("autoTuneInBackground", ByeDpiProfileStore.isAutoTuneInBackgroundEnabled())
                .put("standaloneProfileId", standalone?.id ?: JSONObject.NULL)
                .put("presets", presets)
                .put("configuredProfiles", configured)
        }

        override fun getProfileDetails(profileId: Long): JSONObject {
            val entity = ProfileManager.getProfile(profileId) ?: error("Profile not found: $profileId")
            val bean = runCatching { entity.requireBean() }.getOrNull()
            val built = runCatching { buildConfig(entity, forTest = false) }.getOrNull()
            val configObj = built?.let { runCatching { JSONObject(it.config) }.getOrNull() }
            val outboundsSummary = JSONArray()
            configObj?.optJSONArray("outbounds")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val ob = arr.optJSONObject(i) ?: continue
                    outboundsSummary.put(
                        JSONObject()
                            .put("tag", ob.optString("tag"))
                            .put("type", ob.optString("type"))
                            .put("detour", ob.optString("detour").ifBlank { JSONObject.NULL })
                            .put("transport", ob.optJSONObject("transport")?.optString("type") ?: JSONObject.NULL)
                            .put("tlsEnabled", ob.optJSONObject("tls")?.optBoolean("enabled") == true)
                            .put("realityEnabled", ob.optJSONObject("tls")?.optJSONObject("reality")?.optBoolean("enabled") == true)
                    )
                }
            }
            val cfg = ByeDpiProfileStore.getConfig(entity.id)
            val effective = ByeDpiProfileStore.resolveEffectivePreset(entity, bean)
            return sanitizedProfile(entity).apply {
                put("supportsByeDpi", ByeDpiPresets.supportsByeDpiBean(bean))
                put("isStandaloneByeDpi", ByeDpiPresets.isStandaloneByeDpiBean(bean))
                put("byeDpiMode", cfg.mode)
                put("byeDpiEffectivePreset", effective?.id ?: JSONObject.NULL)
                put("configCompatible", built != null)
                put("byeDpiServiceCount", built?.byeDpiServices?.size ?: 0)
                put("dnsFinal", configObj?.optJSONObject("dns")?.optString("final") ?: JSONObject.NULL)
                put("fakeIpEnabled", configObj?.optJSONObject("dns")?.optJSONObject("fakeip")?.optBoolean("enabled") == true)
                if (bean is StandardV2RayBean) {
                    val trimmedPath = bean.path.orEmpty().trim()
                    if (bean.type == "xhttp" || bean.type == "splithttp") {
                        put("xhttpMode", bean.earlyDataHeaderName?.takeIf { it.isNotBlank() } ?: "auto")
                    }
                    put("pathIsRoot", trimmedPath.isEmpty() || trimmedPath == "/")
                    put("pathTrailingSlash", trimmedPath.endsWith("/"))
                    put("pathHasQuery", trimmedPath.contains("?"))
                    put("hasExplicitHost", !bean.host.isNullOrBlank())
                    put("alpn", bean.alpn?.takeIf { it.isNotBlank() } ?: JSONObject.NULL)
                }
                put("outboundsSummary", outboundsSummary)
            }
        }

        override fun performUiAction(action: String, arg: String?, index: Int): JSONObject {
            val ctx = appContext ?: error("App context unavailable")
            return DiagnosticUiBridge.performAction(ctx, action, arg, index)
        }

        override fun createByeDpiStandalone(groupId: Long?, presetId: String?, select: Boolean, connect: Boolean): JSONObject {
            val ctx = appContext ?: error("App context unavailable")
            val targetGroup = groupId ?: DataStore.selectedGroup.takeIf { it > 0L }
                ?: SagerDatabase.groupDao.allGroups().firstOrNull()?.id ?: 1L
            val created = runBlocking(Dispatchers.IO) {
                ByeDpiProfileStore.ensureStandaloneProfile(
                    targetGroup,
                    presetId ?: ByeDpiPresets.DEFAULT_STANDALONE_PRESET_ID,
                )
            }
            if (select || connect) {
                DataStore.selectedProxy = created.id
                DataStore.selectedGroup = created.groupId
            }
            if (connect) {
                if (DataStore.serviceState.started) {
                    SagerNet.reloadService()
                } else if (DataStore.serviceMode != Key.MODE_VPN || AndroidVpnService.prepare(ctx) == null) {
                    SagerNet.startService()
                }
            }
            DiagnosticTimeline.record("MCP_BYEDPI", "STANDALONE", created.id, "preset=${presetId ?: ByeDpiPresets.DEFAULT_STANDALONE_PRESET_ID}, connect=$connect", process = "ui")
            return JSONObject()
                .put("profileId", created.id)
                .put("groupId", created.groupId)
                .put("name", created.displayName())
                .put("selected", DataStore.selectedProxy == created.id)
                .put("connectedOrReloaded", connect)
        }

        override fun configureProfileByeDpi(profileId: Long, mode: String, reload: Boolean): JSONObject {
            val entity = ProfileManager.getProfile(profileId) ?: error("Profile not found: $profileId")
            val bean = runCatching { entity.requireBean() }.getOrNull()
            require(ByeDpiPresets.supportsByeDpiBean(bean)) { "Profile $profileId protocol does not support ByeDPI" }
            val validModes = setOf(ByeDpiPresets.MODE_OFF, ByeDpiPresets.MODE_AUTO) + ByeDpiPresets.PRESETS.map { it.id }
            require(mode in validModes) { "Unsupported ByeDPI mode: $mode" }
            ByeDpiProfileStore.setMode(entity.id, mode)
            val isActive = DataStore.serviceState.started && DataStore.currentProfile == entity.id
            if (reload && isActive) {
                SagerNet.reloadService()
            }
            DiagnosticTimeline.record("MCP_BYEDPI", "CONFIGURE", entity.id, "mode=$mode, reloaded=${reload && isActive}", process = "ui")
            return JSONObject()
                .put("profileId", entity.id)
                .put("mode", mode)
                .put("reloaded", reload && isActive)
        }

        override fun tuneByeDpiProfile(profileId: Long?, groupId: Long?, quickMode: Boolean): JSONObject {
            val ctx = appContext ?: error("App context unavailable")
            if (groupId != null && profileId == null) {
                ProfileQualityBackgroundManager.startExplicitGroupByeDpiTune(ctx, groupId)
                return JSONObject().put("started", true).put("scope", "group").put("groupId", groupId)
            }
            val targetId = profileId ?: DataStore.selectedProxy
            val entity = ProfileManager.getProfile(targetId) ?: error("Profile not found: $targetId")
            val report = synchronized(probeLock) {
                runBlocking(Dispatchers.IO) {
                    ByeDpiAutoTuner.tuneProfile(entity, quickMode = quickMode)
                }
            } ?: error("Profile $targetId does not support ByeDPI")
            val arr = JSONArray()
            report.benchmarks.forEach { b ->
                arr.put(
                    JSONObject()
                        .put("modeOrPresetId", b.modeOrPresetId)
                        .put("available", b.available)
                        .put("latencyMs", b.latencyMs)
                        .put("speedBps", b.speedBps)
                        .put("bytesTransferred", b.bytesTransferred)
                        .put("error", b.error ?: JSONObject.NULL)
                )
            }
            return JSONObject()
                .put("profileId", report.profileId)
                .put("profileName", report.profileName)
                .put("chosenModeOrPresetId", report.decision.chosenModeOrPresetId)
                .put("chosenLatencyMs", report.decision.chosenLatencyMs)
                .put("chosenSpeedBps", report.decision.chosenSpeedBps)
                .put("workingCandidates", report.decision.workingCandidates)
                .put("candidatesTested", report.decision.candidatesTested)
                .put("benchmarks", arr)
                .put("summaryText", ByeDpiAutoTuner.formatReportSummary(report))
        }

        override fun runGroupQualityCheck(groupId: Long?, profileId: Long?, measureSpeed: Boolean): JSONObject {
            val ctx = appContext ?: error("App context unavailable")
            if (profileId != null) {
                val entity = ProfileManager.getProfile(profileId) ?: error("Profile not found: $profileId")
                val urlRes = runUrlTest(entity.id)
                var speedBps = 0L
                if (measureSpeed && urlRes.optBoolean("available", false)) {
                    val bench = synchronized(probeLock) {
                        runBlocking(Dispatchers.IO) {
                            SpeedTestInstance(entity).measure()
                        }
                    }
                    speedBps = bench?.bytesPerSecond ?: 0L
                }
                if (speedBps > 0L) {
                    ProfileQualityStore.recordBandwidth(entity.id, speedBps, 0L, 0L, 0L)
                }
                return urlRes.put("speedBps", speedBps)
            }
            if (groupId != null) {
                ProfileQualityBackgroundManager.startExplicitGroupCheck(ctx, groupId)
                return JSONObject().put("started", true).put("groupId", groupId)
            }
            ProfileQualityBackgroundManager.triggerAllDueNow(ctx, force = true)
            return JSONObject().put("started", true).put("scope", "all_due")
        }

        override fun configureAutoFailover(
            enabled: Boolean?,
            profileIds: List<Long>?,
            useRecommendedOrder: Boolean,
            smartRanking: Boolean?,
            rerankNow: Boolean,
        ): JSONObject {
            enabled?.let { TvAutoFailoverPreferences.enabled = it }
            smartRanking?.let { TvAutoFailoverPreferences.smartRankingEnabled = it }
            if (useRecommendedOrder) {
                val eligible = SagerDatabase.proxyDao.getAll().filter {
                    io.nekohasekai.sagernet.ui.tv.ProfileCatalogPolicy.isEligibleFailoverProfile(
                        io.nekohasekai.sagernet.ui.tv.FailoverCandidateInfo(
                            id = it.id,
                            name = it.displayName().orEmpty(),
                            serverAddress = runCatching { it.requireBean().serverAddress }.getOrDefault(""),
                            pingMs = it.ping,
                            status = it.status,
                            groupId = it.groupId,
                        ),
                    )
                }
                val recommended = ProfileQualityStore.sortEntities(eligible).map { it.id }
                TvAutoFailoverPreferences.fallbackOrder = recommended
            } else if (profileIds != null) {
                TvAutoFailoverPreferences.fallbackOrder = profileIds
                if (TvAutoFailoverPreferences.smartRankingEnabled) {
                    io.nekohasekai.sagernet.ui.tv.TvAutoFailoverCoordinator.reRankCheckedProfiles()
                }
            } else if (rerankNow || smartRanking == true) {
                io.nekohasekai.sagernet.ui.tv.TvAutoFailoverCoordinator.reRankCheckedProfiles(forceSort = rerankNow)
            }
            return JSONObject()
                .put("autoFailoverEnabled", TvAutoFailoverPreferences.enabled)
                .put("autoFailoverSmartRanking", TvAutoFailoverPreferences.smartRankingEnabled)
                .put("autoFailoverOrder", JSONArray(TvAutoFailoverPreferences.fallbackOrder))
        }

        override fun configureTvOverlay(mode: String?, testBanner: Boolean, durationSeconds: Int?): JSONObject {
            val ctx = appContext ?: error("App context unavailable")
            if (!mode.isNullOrBlank()) {
                TvOverlayPreferences.mode = TvOverlayMode.fromId(mode)
            }
            if (durationSeconds != null) {
                TvOverlayPreferences.durationSeconds = durationSeconds
            }
            if (testBanner) {
                TvStatusOverlayManager.showTestOverlay(ctx)
            }
            return JSONObject()
                .put("mode", TvOverlayPreferences.mode.id)
                .put("durationSeconds", TvOverlayPreferences.durationSeconds)
                .put("canDrawSystemOverlays", TvOverlayPreferences.canDrawSystemOverlays(ctx))
                .put("testBannerTriggered", testBanner)
        }

        override fun updateRuntimeSettings(settings: JSONObject): JSONObject {
            if (settings.has("log_level")) {
                DataStore.logLevel = settings.getInt("log_level").coerceIn(0, 4)
                Libcore.setLogEnabled(DataStore.logLevel > 0)
            }
            if (settings.has("overlay_duration_seconds")) {
                TvOverlayPreferences.durationSeconds = settings.getInt("overlay_duration_seconds")
            }
            if (settings.has("enable_fake_dns")) {
                DataStore.enableFakeDns = settings.getBoolean("enable_fake_dns")
            }
            if (settings.has("allow_lan_access")) {
                DataStore.allowAccess = settings.getBoolean("allow_lan_access")
            }
            if (settings.has("bypass_lan")) {
                DataStore.bypassLan = settings.getBoolean("bypass_lan")
            }
            if (settings.has("mtu")) {
                DataStore.mtu = settings.getInt("mtu").coerceIn(1280, 9000)
            }
            if (settings.has("ipv6_mode")) {
                DataStore.ipv6Mode = settings.getInt("ipv6_mode").coerceIn(0, 3)
            }
            if (settings.has("enable_dns_routing")) {
                DataStore.enableDnsRouting = settings.getBoolean("enable_dns_routing")
            }
            if (settings.has("ru_protection")) {
                val ctx = appContext ?: SagerNet.application
                io.nekohasekai.sagernet.bg.RuProtectionManager.setEnabled(
                    settings.getBoolean("ru_protection"),
                    ctx,
                    reloadIfRunning = false,
                )
            }
            if (settings.has("global_exit_proxy_id")) {
                DataStore.globalExitProxy = settings.getLong("global_exit_proxy_id")
            }
            if (settings.has("global_exit_proxy_enabled")) {
                DataStore.globalExitProxyEnabled = settings.getBoolean("global_exit_proxy_enabled")
            }
            if (settings.has("app_monitor_enabled")) {
                DataStore.appMonitorEnabled = settings.getBoolean("app_monitor_enabled")
            }
            if (settings.has("app_monitor_auto_exclude_ru")) {
                DataStore.appMonitorAutoExcludeRu = settings.getBoolean("app_monitor_auto_exclude_ru")
            }
            val reload = settings.optBoolean("reload", false) && DataStore.serviceState.started
            if (reload) {
                SagerNet.reloadService()
            }
            return JSONObject()
                .put("logLevel", DataStore.logLevel)
                .put("overlayDurationSeconds", TvOverlayPreferences.durationSeconds)
                .put("enableFakeDns", DataStore.enableFakeDns)
                .put("allowLanAccess", DataStore.allowAccess)
                .put("bypassLan", DataStore.bypassLan)
                .put("mtu", DataStore.mtu)
                .put("ipv6Mode", DataStore.ipv6Mode)
                .put("enableDnsRouting", DataStore.enableDnsRouting)
                .put("ruProtection", DataStore.ruProtection)
                .put("globalExitProxyEnabled", DataStore.globalExitProxyEnabled)
                .put("globalExitProxyId", DataStore.globalExitProxy)
                .put("appMonitorEnabled", DataStore.appMonitorEnabled)
                .put("appMonitorAutoExcludeRu", DataStore.appMonitorAutoExcludeRu)
                .put("reloaded", reload)
        }

        override fun uploadApkUpdate(args: JSONObject): JSONObject {
            val ctx = appContext ?: error("App context unavailable")
            val action = args.optString("action", "status").trim()
            return when (action) {
                "status" -> io.nekohasekai.sagernet.ui.update.ApkPushUpdater.status(ctx)
                "start" -> io.nekohasekai.sagernet.ui.update.ApkPushUpdater.startSession(
                    context = ctx,
                    fileName = args.optString("file_name", "").takeIf { it.isNotBlank() },
                    totalSize = args.optLong("total_size", -1L),
                    expectedSha256 = args.optString("sha256", "").takeIf { it.isNotBlank() },
                )
                "append" -> io.nekohasekai.sagernet.ui.update.ApkPushUpdater.appendChunk(
                    sessionId = args.optString("session_id", "").trim().also { require(it.isNotBlank()) { "session_id is required" } },
                    chunkBase64 = args.optString("chunk_base64", "").also { require(it.isNotBlank()) { "chunk_base64 is required" } },
                    offset = args.optLong("offset", -1L),
                )
                "finish" -> io.nekohasekai.sagernet.ui.update.ApkPushUpdater.finishSession(
                    context = ctx,
                    sessionId = args.optString("session_id", "").trim().also { require(it.isNotBlank()) { "session_id is required" } },
                    expectedSha256 = args.optString("sha256", "").takeIf { it.isNotBlank() },
                    install = args.optBoolean("install", true),
                )
                "pull_url" -> io.nekohasekai.sagernet.ui.update.ApkPushUpdater.pullFromUrl(
                    context = ctx,
                    rawUrl = args.optString("url", "").trim().also { require(it.isNotBlank()) { "url is required" } },
                    expectedSha256 = args.optString("sha256", "").takeIf { it.isNotBlank() },
                    install = args.optBoolean("install", true),
                )
                else -> error("Unsupported upload_apk_update action: $action")
            }
        }

        override fun manageProfile(action: String, args: JSONObject): JSONObject {
            return when (action) {
                "import_link" -> {
                    val link = args.optString("link", "").trim()
                    require(link.isNotBlank()) { "link is required" }
                    val targetGroup = args.optLong("group_id", -1L).takeIf { it > 0 }
                        ?: DataStore.selectedGroupForImport()
                    val createdIds = JSONArray()
                    runBlocking(Dispatchers.IO) {
                        val beans = runCatching { parseProxies(link) }.getOrNull().orEmpty()
                        require(beans.isNotEmpty()) { "Unable to parse profile link" }
                        beans.forEach { bean ->
                            val created = ProfileManager.createProfile(targetGroup, bean)
                            createdIds.put(created.id)
                        }
                    }
                    JSONObject().put("importedCount", createdIds.length()).put("profileIds", createdIds).put("groupId", targetGroup)
                }
                "rename" -> {
                    val pid = args.optLong("profile_id", -1L)
                    val name = args.optString("name", "").trim()
                    require(pid > 0 && name.isNotBlank()) { "profile_id and name are required" }
                    val entity = ProfileManager.getProfile(pid) ?: error("Profile not found: $pid")
                    val bean = entity.requireBean()
                    bean.name = name
                    runBlocking(Dispatchers.IO) {
                        ProfileManager.updateProfile(entity)
                    }
                    JSONObject().put("profileId", entity.id).put("name", entity.displayName())
                }
                "delete" -> {
                    val pid = args.optLong("profile_id", -1L)
                    require(pid > 0) { "profile_id is required" }
                    val entity = ProfileManager.getProfile(pid) ?: error("Profile not found: $pid")
                    require(!(DataStore.serviceState.started && DataStore.currentProfile == pid)) {
                        "Stop VPN before deleting active profile"
                    }
                    runBlocking(Dispatchers.IO) {
                        ProfileManager.deleteProfile(entity.groupId, entity.id)
                    }
                    JSONObject().put("deletedProfileId", pid)
                }
                "clear_errors" -> {
                    val pid = args.optLong("profile_id", -1L).takeIf { it > 0 }
                    runBlocking(Dispatchers.IO) {
                        if (pid != null) {
                            val entity = ProfileManager.getProfile(pid) ?: error("Profile not found: $pid")
                            if (entity.error != null || entity.status == 2) {
                                entity.error = null
                                if (entity.status == 2) entity.status = 0
                                ProfileManager.updateProfile(entity)
                            }
                            if (ConnectionDiagnosticJournal.read(pid) != null) {
                                ConnectionDiagnosticJournal.clear()
                            }
                        } else {
                            ConnectionDiagnosticJournal.clear()
                            SagerDatabase.proxyDao.getAll().forEach { entity ->
                                if (entity.error != null || entity.status == 2) {
                                    entity.error = null
                                    if (entity.status == 2) entity.status = 0
                                    ProfileManager.updateProfile(entity)
                                }
                            }
                        }
                    }
                    JSONObject().put("cleared", true).put("profileId", pid ?: JSONObject.NULL)
                }
                else -> error("Unsupported action: $action")
            }
        }

        override fun runDiagnosticSandbox(args: JSONObject): JSONObject {
            val ctx = appContext ?: error("App context unavailable")
            return DiagnosticSandboxRunner.execute(ctx, args, probeLock)
        }

        override fun runCli(args: JSONObject): JSONObject {
            return DiagnosticCliEngine.execute(this, args)
        }

        override fun appTelemetry(action: String, args: JSONObject): JSONObject {
            val ctx = appContext ?: SagerNet.application
            return when (action.lowercase()) {
                "clear" -> {
                    io.nekohasekai.sagernet.bg.AppTelemetryJournal.clear(ctx)
                    JSONObject().put("cleared", true)
                }
                "exclude" -> {
                    val pkg = args.optString("package", "").trim()
                    require(pkg.isNotEmpty()) { "package is required" }
                    io.nekohasekai.sagernet.bg.RuProtectionManager.setAppExcludedManually(pkg, true, ctx, reloadIfRunning = true)
                    JSONObject().put("package", pkg).put("excluded", true)
                }
                "include" -> {
                    val pkg = args.optString("package", "").trim()
                    require(pkg.isNotEmpty()) { "package is required" }
                    io.nekohasekai.sagernet.bg.RuProtectionManager.setAppExcludedManually(pkg, false, ctx, reloadIfRunning = true)
                    JSONObject().put("package", pkg).put("excluded", false)
                }
                else -> io.nekohasekai.sagernet.bg.AppTelemetryJournal.toJson(
                    io.nekohasekai.sagernet.bg.AppTelemetryJournal.readSnapshot(ctx)
                )
            }
        }

        override fun configureRuProtection(args: JSONObject): JSONObject {
            val ctx = appContext ?: SagerNet.application
            if (args.has("enabled")) {
                io.nekohasekai.sagernet.bg.RuProtectionManager.setEnabled(
                    args.getBoolean("enabled"),
                    ctx,
                    reloadIfRunning = false,
                )
            }
            if (args.has("monitor_enabled")) {
                DataStore.appMonitorEnabled = args.getBoolean("monitor_enabled")
            }
            if (args.has("auto_exclude_ru")) {
                DataStore.appMonitorAutoExcludeRu = args.getBoolean("auto_exclude_ru")
            }
            if (args.has("global_exit_proxy_id")) {
                DataStore.globalExitProxy = args.getLong("global_exit_proxy_id")
            }
            if (args.has("global_exit_proxy_enabled")) {
                DataStore.globalExitProxyEnabled = args.getBoolean("global_exit_proxy_enabled")
            }
            args.optJSONArray("exclude_packages")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val pkg = arr.optString(i, "").trim()
                    if (pkg.isNotEmpty()) {
                        io.nekohasekai.sagernet.bg.RuProtectionManager.setAppExcludedManually(
                            pkg,
                            excluded = true,
                            context = ctx,
                            reloadIfRunning = false,
                        )
                    }
                }
            }
            args.optJSONArray("include_packages")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val pkg = arr.optString(i, "").trim()
                    if (pkg.isNotEmpty()) {
                        io.nekohasekai.sagernet.bg.RuProtectionManager.setAppExcludedManually(
                            pkg,
                            excluded = false,
                            context = ctx,
                            reloadIfRunning = false,
                        )
                    }
                }
            }
            if (args.optBoolean("rescan_catalog", false)) {
                io.nekohasekai.sagernet.utils.PackageCache.awaitLoadSync()
                io.nekohasekai.sagernet.bg.RuProtectionManager.syncFromPackageCache(
                    io.nekohasekai.sagernet.utils.PackageCache.safeInstalledPackageKeys(),
                    notifyReload = false,
                    context = ctx,
                )
            }
            if (args.optBoolean("clear_telemetry", false)) {
                io.nekohasekai.sagernet.bg.AppTelemetryJournal.clear(ctx)
            }
            val shouldReload = args.optBoolean("reload", true) && DataStore.serviceState.started
            if (shouldReload) {
                SagerNet.reloadService()
            }
            io.nekohasekai.sagernet.utils.PackageCache.awaitLoadSync()
            val installedKeys = io.nekohasekai.sagernet.utils.PackageCache.safeInstalledPackageKeys()
            val individualSet = io.nekohasekai.sagernet.bg.RuProtectionPolicy.parsePackageList(DataStore.individual)
            val activeRu = if (DataStore.ruProtection) {
                io.nekohasekai.sagernet.bg.RuProtectionManager.activeExclusions(installedKeys, ctx)
            } else {
                emptySet()
            }
            val proxyAppsMode = when {
                !DataStore.proxyApps -> "all"
                DataStore.bypass -> "bypass"
                else -> "allowlist"
            }
            val excludedApps = installedKeys
                .asSequence()
                .filter { pkg ->
                    pkg != io.nekohasekai.sagernet.BuildConfig.APPLICATION_ID &&
                        io.nekohasekai.sagernet.bg.RuProtectionPolicy.isAppExcludedFromVpn(
                            packageName = pkg,
                            proxyApps = DataStore.proxyApps,
                            bypassMode = DataStore.bypass,
                            individual = individualSet,
                            ruProtectionEnabled = DataStore.ruProtection,
                            activeRuExclusions = activeRu,
                        )
                }
                .sorted()
                .toList()
            val promotedApps = io.nekohasekai.sagernet.bg.RuProtectionManager.telemetryPromotedPackages().sorted()
            return JSONObject()
                .put("ruProtection", DataStore.ruProtection)
                .put("monitorEnabled", DataStore.appMonitorEnabled)
                .put("autoExcludeRu", DataStore.appMonitorAutoExcludeRu)
                .put("proxyAppsMode", proxyAppsMode)
                .put("globalExitProxyEnabled", DataStore.globalExitProxyEnabled)
                .put("globalExitProxyId", DataStore.globalExitProxy)
                .put("excludedCount", excludedApps.size)
                .put("excludedApps", JSONArray(excludedApps))
                .apply {
                    if (proxyAppsMode == "allowlist") {
                        put("allowlistedCount", individualSet.size)
                        put("allowlistedApps", JSONArray(individualSet.sorted()))
                    }
                }
                .put("telemetryPromotedApps", JSONArray(promotedApps))
                .put("reloaded", shouldReload)
        }

        override fun configureDirectDomains(args: JSONObject): JSONObject {
            val ctx = appContext ?: SagerNet.application
            val action = args.optString("action", "list").trim().lowercase().ifBlank { "list" }
            require(action in setOf("list", "add", "remove", "set", "clear")) { "Unsupported action: $action" }

            fun normalizeDomain(raw: String): String? {
                var s = raw.trim().lowercase()
                if (s.isEmpty()) return null
                for (prefix in listOf("geosite:", "full:", "domain:", "regexp:", "keyword:")) {
                    if (s.startsWith(prefix)) return s
                }
                if (s.contains("://")) {
                    s = runCatching { java.net.URI(s).host }.getOrNull().orEmpty()
                } else {
                    s = s.substringBefore('/').substringBefore('?').substringBefore('#').substringBefore(':')
                }
                s = s.trim('.').removePrefix("www.")
                if (s.isEmpty() || s == "localhost" || !s.contains('.')) return null
                if (!s.matches(Regex("[a-z0-9.-]{3,253}"))) return null
                return s
            }

            val incoming = mutableListOf<String>()
            args.optJSONArray("domains")?.let { arr ->
                for (i in 0 until arr.length()) {
                    normalizeDomain(arr.optString(i, ""))?.let { if (it !in incoming) incoming += it }
                }
            }
            val singleDomain = args.optString("domain", "")
            if (singleDomain.isNotBlank()) {
                normalizeDomain(singleDomain)?.let { if (it !in incoming) incoming += it }
            }

            val rawRuleName = args.optString("rule_name", "").trim()
            val ruleName = if (rawRuleName.isNotEmpty() && rawRuleName.length <= 64 &&
                rawRuleName.matches(Regex("[A-Za-z0-9 ._\\-()]+"))
            ) {
                rawRuleName
            } else {
                "TubePilot Direct Bypass"
            }
            val hasPackagesArg = args.has("packages")
            val incomingPackages = mutableListOf<String>()
            args.optJSONArray("packages")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val pkg = arr.optString(i, "").trim()
                    if (pkg.matches(Regex("[A-Za-z0-9._]{3,128}")) && pkg !in incomingPackages) {
                        incomingPackages += pkg
                    }
                }
            }
            var changed = false
            var ruleId = -1L
            var resultPackages = emptyList<String>()
            val resultDomains = runBlocking(Dispatchers.IO) {
                val existing = SagerDatabase.rulesDao.allRules().firstOrNull { it.name == ruleName }
                val currentList = existing?.domains.orEmpty()
                    .lineSequence()
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
                    .toMutableList()
                val currentPackages = existing?.packages.orEmpty()
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
                    .toSet()
                val nextPackages = if (hasPackagesArg) incomingPackages.toSet() else currentPackages

                val updated = when (action) {
                    "list" -> currentList
                    "clear" -> {
                        if (existing != null) {
                            ProfileManager.deleteRule(existing.id)
                            changed = true
                        }
                        mutableListOf()
                    }
                    "set" -> {
                        val next = incoming.toMutableList()
                        if (next != currentList || nextPackages != currentPackages || existing == null || !existing.enabled || existing.outbound != -1L) {
                            changed = true
                        }
                        next
                    }
                    "add" -> {
                        val next = currentList.toMutableList()
                        incoming.forEach { d ->
                            if (d !in next) {
                                next += d
                                changed = true
                            }
                        }
                        if (existing == null && next.isNotEmpty()) changed = true
                        if (existing != null && (!existing.enabled || existing.outbound != -1L || nextPackages != currentPackages)) {
                            changed = true
                        }
                        next
                    }
                    "remove" -> {
                        val removeSet = incoming.toSet()
                        val next = currentList.filterNot { it in removeSet }.toMutableList()
                        if (next.size != currentList.size) changed = true
                        next
                    }
                    else -> currentList
                }

                if (action != "list" && action != "clear") {
                    if (updated.isEmpty()) {
                        if (existing != null) {
                            ProfileManager.deleteRule(existing.id)
                            changed = true
                        }
                        resultPackages = emptyList()
                    } else if (existing == null) {
                        val created = ProfileManager.createRule(
                            RuleEntity(
                                name = ruleName,
                                enabled = true,
                                domains = updated.joinToString("\n"),
                                packages = nextPackages,
                                outbound = -1L,
                            )
                        )
                        ruleId = created.id
                        resultPackages = nextPackages.sorted()
                    } else {
                        existing.enabled = true
                        existing.outbound = -1L
                        existing.domains = updated.joinToString("\n")
                        existing.packages = nextPackages
                        ProfileManager.updateRule(existing)
                        ruleId = existing.id
                        resultPackages = nextPackages.sorted()
                    }
                } else {
                    ruleId = existing?.id ?: -1L
                    resultPackages = if (action == "clear") emptyList() else currentPackages.sorted()
                }
                updated
            }

            if (args.optBoolean("enable_ru_protection", false) && !DataStore.ruProtection) {
                io.nekohasekai.sagernet.bg.RuProtectionManager.setEnabled(
                    true,
                    ctx,
                    reloadIfRunning = false,
                )
                changed = true
            }

            val shouldReload = changed && args.optBoolean("reload", true) && DataStore.serviceState.started
            if (shouldReload) {
                SagerNet.reloadService()
            }

            return JSONObject()
                .put("ok", true)
                .put("action", action)
                .put("ruleName", ruleName)
                .put("domains", JSONArray(resultDomains))
                .put("packages", JSONArray(resultPackages))
                .put("count", resultDomains.size)
                .put("ruProtection", DataStore.ruProtection)
                .put("reloaded", shouldReload)
                .put("ruleId", ruleId)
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
