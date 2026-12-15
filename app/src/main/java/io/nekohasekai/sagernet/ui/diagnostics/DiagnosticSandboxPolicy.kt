package io.nekohasekai.sagernet.ui.diagnostics

import org.json.JSONArray
import org.json.JSONObject
import java.net.URI

/**
 * Pure-JVM validation and redaction rules for TunXBox's allowlisted LAN diagnostic sandbox.
 * Ensures remote diagnostic probes never execute shell commands, access files outside the app,
 * or leak profile credentials/server addresses.
 */
object DiagnosticSandboxPolicy {
    val ALLOWED_ACTIONS: Set<String> = setOf(
        "runtime_env",
        "dns_lookup",
        "tcp_tls_probe",
        "url_probe",
        "byedpi_probe",
        "inspect_built_config",
        "protocol_matrix_benchmark",
        "ip_leak_check",
    )

    private val FORBIDDEN_BYEDPI_FLAGS: Set<String> = setOf(
        "--protect-path",
        "--pidfile",
        "-P",
        "-i",
        "-p",
        "--daemon",
        "-D",
    )

    private val SENSITIVE_CONFIG_KEYS: Set<String> = setOf(
        "password",
        "uuid",
        "private_key",
        "public_key",
        "short_id",
        "token",
        "secret",
        "auth",
        "username",
        "pre_shared_key",
        "local_private_key",
        "peer_public_key",
        "privatekey",
        "publickey",
    )

    fun normalizeAction(raw: String?): String {
        val action = raw.orEmpty().trim().lowercase()
        require(action.isNotBlank()) { "action is required" }
        require(action in ALLOWED_ACTIONS) {
            "Unsupported sandbox action: $action (allowed: ${ALLOWED_ACTIONS.sorted().joinToString(", ")})"
        }
        return action
    }

    fun sanitizeProbeHost(raw: String?): String {
        val host = raw.orEmpty().trim()
        require(host.isNotBlank()) { "host is required" }
        require(host.length <= 253) { "host too long" }
        require(!host.any { it.isWhitespace() || it.code < 0x20 || it in "/\\?#@" }) {
            "Invalid characters in host"
        }
        return host
    }

    fun sanitizeProbeUrl(raw: String?): String {
        val url = raw.orEmpty().trim()
        require(url.isNotBlank()) { "url is required" }
        require(url.length <= 2048) { "url too long" }
        require(!url.any { it.code < 0x20 }) { "Control characters are not allowed in url" }
        val parsed = runCatching { URI(url) }.getOrNull() ?: throw IllegalArgumentException("Malformed URL")
        val scheme = parsed.scheme?.lowercase()
        require(scheme == "http" || scheme == "https") { "Only http/https URLs are supported" }
        require(!parsed.host.isNullOrBlank()) { "URL host is missing" }
        return url
    }

    fun validateByeDpiArgs(rawArgs: List<String>): List<String> {
        require(rawArgs.size <= 32) { "Too many ByeDPI arguments (max 32)" }
        return rawArgs.map { token ->
            val trimmed = token.trim()
            require(trimmed.isNotEmpty()) { "Empty ByeDPI argument token" }
            require(trimmed.length <= 128) { "ByeDPI argument too long" }
            require(!trimmed.any { it.code < 0x20 || it in "`$|;&><" }) {
                "Unsafe character in ByeDPI argument"
            }
            val flagName = trimmed.substringBefore('=')
            require(flagName !in FORBIDDEN_BYEDPI_FLAGS) {
                "Flag $flagName is managed by TunXBox sandbox and cannot be overridden"
            }
            require(!trimmed.contains('/') && !trimmed.contains('\\')) {
                "File path arguments are not allowed in ByeDPI sandbox"
            }
            trimmed
        }
    }

    fun redactBuiltConfigJson(rawConfig: String): JSONObject {
        val root = JSONObject(rawConfig)
        return redactObject(root, isProxyOutbound = false)
    }

    private fun redactObject(obj: JSONObject, isProxyOutbound: Boolean): JSONObject {
        val obType = obj.optString("type", "").lowercase()
        val maskServer = isProxyOutbound || (obType.isNotEmpty() && obType !in setOf("direct", "dns", "block", "selector", "urltest"))
        val out = JSONObject()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val v = obj.opt(k)
            val lk = k.lowercase()
            when {
                lk in SENSITIVE_CONFIG_KEYS -> out.put(k, "[REDACTED]")
                lk == "server" && maskServer && v is String -> {
                    val keepLocal = v == "127.0.0.1" || v == "::1" || v.equals("localhost", true) || v.equals("byedpi.local", true)
                    out.put(k, if (keepLocal) v else "<redacted-host>")
                }
                lk == "server_name" && v is String -> {
                    out.put(k, if (v.isBlank()) v else "<redacted-sni>")
                }
                lk == "host" && v is String && maskServer -> {
                    out.put(k, if (v.isBlank()) v else "<redacted-host-header>")
                }
                lk == "host" && v is JSONArray && maskServer -> {
                    out.put(k, JSONArray().apply { repeat(v.length()) { put("<redacted-host-header>") } })
                }
                v is JSONObject -> out.put(k, redactObject(v, isProxyOutbound = maskServer && (lk == "reality" || lk == "tls" || lk == "transport")))
                v is JSONArray -> out.put(k, redactArray(v, isParentOutbounds = lk == "outbounds"))
                v is String -> out.put(k, DiagnosticLogRedactor.redactLine(v))
                else -> out.put(k, v)
            }
        }
        return out
    }

    private fun redactArray(arr: JSONArray, isParentOutbounds: Boolean): JSONArray {
        val out = JSONArray()
        for (i in 0 until arr.length()) {
            when (val item = arr.opt(i)) {
                is JSONObject -> out.put(redactObject(item, isProxyOutbound = isParentOutbounds))
                is JSONArray -> out.put(redactArray(item, isParentOutbounds = false))
                is String -> out.put(DiagnosticLogRedactor.redactLine(item))
                else -> out.put(item)
            }
        }
        return out
    }
}
