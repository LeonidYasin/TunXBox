package io.nekohasekai.sagernet.desktop

import com.google.gson.JsonObject
import java.io.File
import java.nio.charset.StandardCharsets

/**
 * Coordinates persisted profiles/subscriptions, sing-box config generation, local unprivileged
 * tunxbox-core daemon OR privileged Wintun TunXBoxService, Windows WinINet proxy, and leak checks.
 */
class DesktopController(
    private val store: DesktopProfileStore = DesktopProfileStore(),
    private val coreProcess: WindowsCoreProcess = WindowsCoreProcess(),
    private val systemProxy: WindowsSystemProxy = WindowsSystemProxy(),
    private val runtimeDir: File = DesktopProfileStore.defaultDataDir(),
    private val serviceClient: WindowsServiceClient = WindowsServiceClient(),
) {
    private val localDaemonPort = 8770
    private val localTokenFile = File(runtimeDir, "local-daemon-token")
    private val localDaemonClient = WindowsServiceClient(
        baseUrl = "http://127.0.0.1:$localDaemonPort",
        tokenFile = localTokenFile,
    )

    @Volatile
    var lastError: String? = null
        private set

    @Volatile
    var activeBackendMode: WindowsNetworkMode? = null
        private set

    @Volatile
    private var usingSystemServiceDaemon: Boolean = false

    fun state(): DesktopState = store.load()

    fun isRunning(): Boolean {
        if (usingSystemServiceDaemon) {
            return serviceClient.statusJson()?.get("running")?.asBoolean == true
        }
        return coreProcess.isRunning()
    }

    fun isByeDpiRunning(): Boolean = coreProcess.isByeDpiRunning()

    fun isSystemProxyActive(): Boolean = systemProxy.active

    fun logs(limit: Int = 100): List<String> {
        val daemonLogs = if (usingSystemServiceDaemon) {
            serviceClient.logs()
        } else if (localDaemonClient.isReachable()) {
            localDaemonClient.logs()
        } else {
            emptyList()
        }
        val procLogs = coreProcess.recentLogs(limit)
        return (procLogs + daemonLogs).takeLast(limit)
    }

    fun telemetrySummary(): JsonObject {
        val snap = when {
            usingSystemServiceDaemon -> serviceClient.statusJson()
            localDaemonClient.isReachable() -> localDaemonClient.statusJson()
            else -> null
        }
        return DesktopLeakAuditor.buildTelemetrySummary(snap)
    }

    fun windowsServiceStatus(): WindowsServiceStatus {
        val (installed, running) = WindowsSystemNetwork.queryServiceState()
        val reachable = serviceClient.isReachable()
        return WindowsServiceStatus(installed = installed, running = running, daemonReachable = reachable)
    }

    fun installWindowsService(): Pair<Boolean, String> {
        val corePath = coreProcess.coreExecutablePath()
        if (!File(corePath).isFile) {
            return false to "tunxbox-core.exe not found at $corePath"
        }
        val (code, out) = WindowsSystemNetwork.installServiceWithUac(corePath)
        return if (code == 0) {
            lastError = null
            true to "TunXBoxService installed and started"
        } else {
            val msg = "Service install failed ($code): $out"
            lastError = msg
            false to msg
        }
    }

    @Synchronized
    fun importProfiles(rawInput: String): List<DesktopProfile> {
        val parsed = DesktopProfileStore.parseLinkOrJson(rawInput)
        if (parsed.isEmpty()) return emptyList()
        val cur = store.load()
        val updated = cur.copy(
            profiles = cur.profiles + parsed,
            selectedProfileId = cur.selectedProfileId ?: parsed.first().id,
        )
        store.save(updated)
        lastError = null
        return parsed
    }

    @Synchronized
    fun addAndFetchSubscription(url: String): Result<Int> {
        val trimmed = url.trim()
        if (trimmed.isEmpty()) return Result.failure(IllegalArgumentException("Empty subscription URL"))
        return runCatching {
            val (title, fetched) = DesktopProfileStore.fetchSubscription(trimmed)
            if (fetched.isEmpty()) throw IllegalStateException("Subscription returned 0 valid profiles")
            val cur = store.load()
            val sub = DesktopSubscription(name = title, url = trimmed, updatedAtMs = System.currentTimeMillis())
            val remainingSubs = cur.subscriptions.filterNot { it.url == trimmed } + sub
            val remainingProfiles = cur.profiles.filterNot { it.group == title } + fetched
            val next = cur.copy(
                subscriptions = remainingSubs,
                profiles = remainingProfiles,
                selectedProfileId = if (cur.selectedProfileId != null && remainingProfiles.any { it.id == cur.selectedProfileId }) {
                    cur.selectedProfileId
                } else {
                    fetched.first().id
                },
            )
            store.save(next)
            lastError = null
            fetched.size
        }.onFailure { lastError = it.message }
    }

    @Synchronized
    fun updateAllSubscriptions(): Int {
        val cur = store.load()
        var updatedCount = 0
        var profiles = cur.profiles.toMutableList()
        val nextSubs = cur.subscriptions.map { sub ->
            runCatching {
                val (title, fetched) = DesktopProfileStore.fetchSubscription(sub.url)
                if (fetched.isNotEmpty()) {
                    profiles.removeAll { it.group == sub.name || it.group == title }
                    profiles.addAll(fetched)
                    updatedCount += fetched.size
                }
                sub.copy(name = title, updatedAtMs = System.currentTimeMillis(), lastError = null)
            }.getOrElse { err ->
                sub.copy(lastError = err.message ?: "Update failed")
            }
        }
        val selectedOk = cur.selectedProfileId != null && profiles.any { it.id == cur.selectedProfileId }
        store.save(
            cur.copy(
                subscriptions = nextSubs,
                profiles = profiles,
                selectedProfileId = if (selectedOk) cur.selectedProfileId else profiles.firstOrNull()?.id,
            ),
        )
        return updatedCount
    }

    @Synchronized
    fun selectProfile(id: String): DesktopState {
        val cur = store.load()
        val next = cur.copy(selectedProfileId = id)
        store.save(next)
        return next
    }

    @Synchronized
    fun deleteProfile(id: String): DesktopState {
        val cur = store.load()
        val remaining = cur.profiles.filterNot { it.id == id }
        val next = cur.copy(
            profiles = remaining,
            selectedProfileId = if (cur.selectedProfileId == id) remaining.firstOrNull()?.id else cur.selectedProfileId,
            exitVpsProfileId = if (cur.exitVpsProfileId == id) null else cur.exitVpsProfileId,
            exitVpsEnabled = if (cur.exitVpsProfileId == id) false else cur.exitVpsEnabled,
        )
        store.save(next)
        return next
    }

    @Synchronized
    fun addExcludedProcess(procName: String): DesktopState {
        val cleaned = procName.trim().substringAfterLast('\\').substringAfterLast('/')
        if (cleaned.isBlank() || cleaned == "unknown") return store.load()
        val cur = store.load()
        val nextList = (cur.excludedProcesses + cleaned).distinct()
        val next = cur.copy(excludedProcesses = nextList)
        store.save(next)
        return next
    }

    @Synchronized
    fun removeExcludedProcess(procName: String): DesktopState {
        val cur = store.load()
        val next = cur.copy(excludedProcesses = cur.excludedProcesses.filterNot { it.equals(procName.trim(), ignoreCase = true) })
        store.save(next)
        return next
    }

    @Synchronized
    fun updateSettings(
        ruProtection: Boolean? = null,
        networkMode: WindowsNetworkMode? = null,
        mixedPort: Int? = null,
        exitVpsEnabled: Boolean? = null,
        exitVpsProfileId: String? = null,
        byeDpiEnabled: Boolean? = null,
        byeDpiArgs: String? = null,
        language: String? = null,
    ): DesktopState {
        val cur = store.load()
        val next = cur.copy(
            ruProtection = ruProtection ?: cur.ruProtection,
            networkMode = networkMode ?: cur.networkMode,
            mixedPort = mixedPort?.takeIf { it in 1024..65535 } ?: cur.mixedPort,
            exitVpsEnabled = exitVpsEnabled ?: cur.exitVpsEnabled,
            exitVpsProfileId = exitVpsProfileId ?: cur.exitVpsProfileId,
            byeDpiEnabled = byeDpiEnabled ?: cur.byeDpiEnabled,
            byeDpiArgs = byeDpiArgs?.takeIf { it.isNotBlank() } ?: cur.byeDpiArgs,
            language = language ?: cur.language,
        )
        store.save(next)
        return next
    }

    @Synchronized
    fun connect(): Result<Unit> {
        val cur = store.load()
        val selected = store.selectedProfile(cur)
        if (selected == null) {
            lastError = "No profile selected"
            return Result.failure(IllegalStateException(lastError))
        }
        val exitVps = store.exitVpsProfile(cur)
        val detectedDns = if (cur.networkMode == WindowsNetworkMode.WINTUN && cur.ruProtection) {
            WindowsSystemNetwork.detectPhysicalIpv4Dns()
        } else {
            "local"
        }
        val configJson = WindowsRuPolicy.buildFromDesktopState(cur, selected, exitVps, detectedDns)
        runtimeDir.mkdirs()
        val cfgFile = File(runtimeDir, "runtime-config.json")
        cfgFile.writeText(configJson, StandardCharsets.UTF_8)

        if (cur.networkMode == WindowsNetworkMode.WINTUN) {
            if (!serviceClient.isReachable()) {
                lastError = "TunXBoxService не запущен. Нажмите «Установить службу Wintun (UAC)» во вкладке Настройки или выберите режим System Proxy."
                return Result.failure(IllegalStateException(lastError))
            }
            coreProcess.stop()
            coreProcess.startByeDpiIfRequested(cur.byeDpiEnabled, cur.byeDpiPort, cur.byeDpiArgs)
            val startRes = serviceClient.startConfig(configJson)
            if (startRes.isFailure) {
                lastError = startRes.exceptionOrNull()?.message ?: "Service start failed"
                return startRes
            }
            usingSystemServiceDaemon = true
            activeBackendMode = WindowsNetworkMode.WINTUN
            systemProxy.disableAndRestore()
            lastError = null
            return Result.success(Unit)
        }

        // SYSTEM_PROXY mode (unprivileged)
        if (serviceClient.isReachable()) {
            serviceClient.stop()
        }
        usingSystemServiceDaemon = false

        val (checkCode, checkOut) = runCatching { coreProcess.checkConfig(cfgFile) }
            .getOrElse { -1 to (it.message ?: "Failed to launch ${coreProcess.coreExecutablePath()}") }
        if (checkCode != 0) {
            lastError = checkOut.ifBlank { "tunxbox-core check exited $checkCode" }
            return Result.failure(IllegalStateException(lastError))
        }

        coreProcess.startDaemon(
            listenAddr = "127.0.0.1:$localDaemonPort",
            tokenFile = localTokenFile,
            startByeDpi = cur.byeDpiEnabled,
            byeDpiPort = cur.byeDpiPort,
            byeDpiArgs = cur.byeDpiArgs,
        )
        val deadline = System.currentTimeMillis() + 5000
        while (System.currentTimeMillis() < deadline && !localDaemonClient.isReachable()) {
            Thread.sleep(100)
        }
        val started = if (localDaemonClient.isReachable()) {
            localDaemonClient.startConfig(configJson)
        } else {
            coreProcess.start(cfgFile, cur.byeDpiEnabled, cur.byeDpiPort, cur.byeDpiArgs)
            Result.success(Unit)
        }
        if (started.isFailure) {
            lastError = started.exceptionOrNull()?.message ?: "Local core start failed"
            coreProcess.stop()
            return started
        }
        systemProxy.enable(port = cur.mixedPort, ruProtection = cur.ruProtection)
        activeBackendMode = WindowsNetworkMode.SYSTEM_PROXY
        lastError = null
        return Result.success(Unit)
    }

    @Synchronized
    fun disconnect() {
        systemProxy.disableAndRestore()
        if (usingSystemServiceDaemon) {
            serviceClient.stop()
        }
        if (localDaemonClient.isReachable()) {
            localDaemonClient.stop()
        }
        usingSystemServiceDaemon = false
        activeBackendMode = null
        coreProcess.stop()
    }

    fun runLeakAudit(): DesktopLeakAuditResult {
        val cur = store.load()
        return DesktopLeakAuditor.runAudit(mixedPort = cur.mixedPort, checkExternalProxy = isRunning())
    }

    fun toggleSystemProxyOnly(): Boolean {
        val cur = store.load()
        return if (systemProxy.active) {
            systemProxy.disableAndRestore()
            false
        } else {
            systemProxy.enable(port = cur.mixedPort, ruProtection = cur.ruProtection)
            true
        }
    }
}
