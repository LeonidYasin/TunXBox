package io.nekohasekai.sagernet.desktop

import java.io.File
import java.nio.charset.StandardCharsets

/**
 * Coordinates persisted desktop profiles, sing-box config generation, tunxbox-core supervision,
 * and Windows per-user WinINet system proxy activation/restoration.
 */
class DesktopController(
    private val store: DesktopProfileStore = DesktopProfileStore(),
    private val coreProcess: WindowsCoreProcess = WindowsCoreProcess(),
    private val systemProxy: WindowsSystemProxy = WindowsSystemProxy(),
    private val runtimeDir: File = DesktopProfileStore.defaultDataDir(),
) {
    @Volatile
    var lastError: String? = null
        private set

    fun state(): DesktopState = store.load()

    fun isRunning(): Boolean = coreProcess.isRunning()

    fun isByeDpiRunning(): Boolean = coreProcess.isByeDpiRunning()

    fun isSystemProxyActive(): Boolean = systemProxy.active

    fun logs(limit: Int = 80): List<String> = coreProcess.recentLogs(limit)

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
    fun updateSettings(
        ruProtection: Boolean? = null,
        networkMode: WindowsNetworkMode? = null,
        mixedPort: Int? = null,
        exitVpsEnabled: Boolean? = null,
        exitVpsProfileId: String? = null,
        byeDpiEnabled: Boolean? = null,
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
        val configJson = WindowsRuPolicy.buildFromDesktopState(cur, selected, exitVps)
        runtimeDir.mkdirs()
        val cfgFile = File(runtimeDir, "runtime-config.json")
        cfgFile.writeText(configJson, StandardCharsets.UTF_8)

        val (checkCode, checkOut) = runCatching { coreProcess.checkConfig(cfgFile) }
            .getOrElse { -1 to (it.message ?: "Failed to launch ${coreProcess.coreExecutablePath()}") }
        if (checkCode != 0) {
            lastError = checkOut.ifBlank { "tunxbox-core check exited $checkCode" }
            return Result.failure(IllegalStateException(lastError))
        }

        coreProcess.start(
            configFile = cfgFile,
            startByeDpi = cur.byeDpiEnabled,
            byeDpiPort = cur.byeDpiPort,
            byeDpiArgs = cur.byeDpiArgs,
        )
        if (cur.networkMode == WindowsNetworkMode.SYSTEM_PROXY) {
            systemProxy.enable(port = cur.mixedPort, ruProtection = cur.ruProtection)
        }
        lastError = null
        return Result.success(Unit)
    }

    @Synchronized
    fun disconnect() {
        systemProxy.disableAndRestore()
        coreProcess.stop()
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
