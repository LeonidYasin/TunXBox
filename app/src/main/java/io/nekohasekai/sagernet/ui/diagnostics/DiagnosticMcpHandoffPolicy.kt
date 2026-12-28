package io.nekohasekai.sagernet.ui.diagnostics

/**
 * Pure JVM ownership and handoff policy between TunXBox UI (`isMainProcess`) and `:bg` service
 * for the local Diagnostic & Bypass HTTP/MCP server (:8766).
 *
 * When the UI process is alive, it hosts the server so `DiagnosticUiBridge` can inspect views
 * and take screenshots. When Android kills the backgrounded UI process under memory pressure (or
 * VPN starts headless via Always-on VPN / Quick Tile), `:bg` takes over `:8766` automatically so
 * peer apps (e.g. TubePilot TV) and LAN diagnostics never lose access.
 */
object DiagnosticMcpHandoffPolicy {
    const val UI_FOREGROUND_CONNECTION_ID = 2
    const val UI_BACKGROUND_CONNECTION_ID = 3
    const val DEFAULT_HANDOFF_WAIT_MS = 800L
    const val DEFAULT_RETRY_STEP_MS = 50L

    fun isUiProcessConnectionId(connectionId: Int): Boolean =
        connectionId == UI_FOREGROUND_CONNECTION_ID || connectionId == UI_BACKGROUND_CONNECTION_ID

    fun hasAliveUiConnection(connectionIds: Collection<Int>): Boolean =
        connectionIds.any(::isUiProcessConnectionId)

    fun shouldBgHostDiagnosticServer(
        serverEnabled: Boolean,
        serviceRunning: Boolean,
        hasAliveUiConnection: Boolean,
    ): Boolean = serverEnabled && serviceRunning && !hasAliveUiConnection

    fun shouldUiWaitBeforeDirectStart(
        serverEnabled: Boolean,
        isBgProcess: Boolean,
    ): Boolean = serverEnabled && !isBgProcess

    fun retryAttemptsForWindow(
        waitWindowMs: Long,
        stepMs: Long = DEFAULT_RETRY_STEP_MS,
    ): Int {
        if (waitWindowMs <= 0L || stepMs <= 0L) return 0
        return ((waitWindowMs + stepMs - 1L) / stepMs).toInt()
    }
}
