package io.nekohasekai.sagernet.ui.diagnostics

import io.nekohasekai.sagernet.database.DataStore
import java.security.SecureRandom

/**
 * Persisted settings for the local LAN/localhost Diagnostic API & MCP server.
 * Enabled by default for LAN/loopback diagnostics & control with a persistent 256-bit Bearer token.
 */
object DiagnosticMcpPreferences {
    private const val KEY_ENABLED = "tunxbox_diag_mcp_enabled"
    private const val KEY_REMOTE_CONTROL = "tunxbox_diag_mcp_remote_control"
    private const val KEY_PORT = "tunxbox_diag_mcp_port"
    private const val KEY_TOKEN = "tunxbox_diag_mcp_token"

    const val DEFAULT_PORT = 8766

    var enabled: Boolean
        get() = DataStore.configurationStore.getBoolean(KEY_ENABLED, true)
        set(value) = DataStore.configurationStore.putBoolean(KEY_ENABLED, value)

    var allowRemoteControl: Boolean
        get() = DataStore.configurationStore.getBoolean(KEY_REMOTE_CONTROL, true)
        set(value) = DataStore.configurationStore.putBoolean(KEY_REMOTE_CONTROL, value)

    var preferredPort: Int
        get() = DataStore.configurationStore.getInt(KEY_PORT, DEFAULT_PORT).takeIf { it in 1024..65535 } ?: DEFAULT_PORT
        set(value) = DataStore.configurationStore.putInt(KEY_PORT, value.coerceIn(1024, 65535))

    fun token(): String {
        val existing = DataStore.configurationStore.getString(KEY_TOKEN)
        if (!existing.isNullOrBlank() && existing.matches(Regex("[0-9a-f]{64}"))) {
            return existing
        }
        return rotateToken()
    }

    fun rotateToken(): String {
        val bytes = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val generated = bytes.joinToString("") { "%02x".format(it.toInt() and 255) }
        DataStore.configurationStore.putString(KEY_TOKEN, generated)
        return generated
    }
}
