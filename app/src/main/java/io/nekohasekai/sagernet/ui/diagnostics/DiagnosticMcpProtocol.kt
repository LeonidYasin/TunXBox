package io.nekohasekai.sagernet.ui.diagnostics

import org.json.JSONArray
import org.json.JSONObject
import java.net.Inet4Address
import java.net.InetAddress
import java.security.MessageDigest

/**
 * Pure HTTP REST + MCP JSON-RPC 2.0 router for local LAN/localhost diagnostics and control.
 * Keeps all parsing, auth, LAN-IP gating, and MCP tool schemas testable on JVM without Android SDK.
 */
object DiagnosticMcpProtocol {
    const val MAX_BODY_BYTES = 256 * 1024
    const val MCP_PROTOCOL_VERSION = "2024-11-05"

    data class HttpResponseData(
        val status: Int,
        val contentType: String,
        val body: String
    )

    interface Backend {
        fun isRemoteControlAllowed(): Boolean
        fun appStatus(): JSONObject
        fun connectionDiagnostics(): JSONObject
        fun timeline(): JSONArray
        fun activeConnections(): JSONObject
        fun recentLogs(maxLines: Int): JSONArray
        fun profilesAndGroups(): JSONObject
        fun subscriptionDiagnostics(): JSONArray
        fun runUrlTest(profileId: Long?): JSONObject
        fun runExtendedDiagnostics(profileId: Long?): JSONObject
        fun selectProfile(profileId: Long, reload: Boolean): JSONObject
        fun controlVpn(action: String): JSONObject
        fun updateSubscription(groupId: Long): JSONObject
    }

    fun isAllowedClientIp(ip: String?): Boolean {
        if (ip.isNullOrBlank()) return false
        val cleaned = ip.substringBefore('%').trim()
        val addr = runCatching { InetAddress.getByName(cleaned) }.getOrNull() ?: return false
        return addr.isLoopbackAddress || addr.isSiteLocalAddress || addr.isLinkLocalAddress
    }

    fun isAllowedHostHeader(hostHeader: String?, expectedPort: Int): Boolean {
        if (hostHeader.isNullOrBlank()) return false
        val trimmed = hostHeader.trim()
        val host: String
        val port: Int?
        if (trimmed.startsWith("[")) {
            val end = trimmed.indexOf(']')
            if (end <= 1) return false
            host = trimmed.substring(1, end)
            val rest = trimmed.substring(end + 1)
            port = if (rest.isEmpty()) null else if (rest.startsWith(":")) rest.substring(1).toIntOrNull() else return false
        } else {
            val colon = trimmed.lastIndexOf(':')
            if (colon <= 0) {
                host = trimmed
                port = null
            } else {
                host = trimmed.substring(0, colon)
                port = trimmed.substring(colon + 1).toIntOrNull() ?: return false
            }
        }
        if (port != null && port != expectedPort) return false
        if (host.equals("localhost", ignoreCase = true)) return true
        val addr = runCatching { InetAddress.getByName(host) }.getOrNull() ?: return false
        return addr.isLoopbackAddress || (addr is Inet4Address && addr.isSiteLocalAddress)
    }

    fun isAllowedOrigin(origin: String?, hostHeader: String?): Boolean {
        if (origin == null) return true
        if (hostHeader.isNullOrBlank()) return false
        return origin == "http://$hostHeader"
    }

    fun tokenMatches(expected: String, headers: Map<String, String>): Boolean {
        val bearer = headers["authorization"]?.let { value ->
            if (value.startsWith("Bearer ", ignoreCase = true)) value.substring(7).trim() else null
        }
        val candidate = bearer ?: headers["x-session-token"]?.trim() ?: return false
        if (expected.isEmpty() || candidate.isEmpty()) return false
        return MessageDigest.isEqual(
            expected.toByteArray(Charsets.UTF_8),
            candidate.toByteArray(Charsets.UTF_8)
        )
    }

    fun handle(
        method: String,
        uri: String,
        query: Map<String, String>,
        headers: Map<String, String>,
        remoteIp: String?,
        expectedPort: Int,
        expectedToken: String,
        body: String?,
        backend: Backend,
        dashboardHtml: () -> String
    ): HttpResponseData {
        if (!isAllowedClientIp(remoteIp)) {
            return jsonError(403, "LAN or localhost access only")
        }
        val hostHeader = headers["host"]
        if (!isAllowedHostHeader(hostHeader, expectedPort)) {
            return jsonError(403, "Invalid host")
        }
        if (!isAllowedOrigin(headers["origin"], hostHeader)) {
            return jsonError(403, "Cross-origin access denied")
        }
        if (uri == "/" && method == "GET") {
            return HttpResponseData(200, "text/html; charset=utf-8", dashboardHtml())
        }
        if (!tokenMatches(expectedToken, headers)) {
            return jsonError(401, "Missing or invalid Bearer token")
        }
        return when {
            uri == "/mcp" && method == "POST" -> handleMcp(body.orEmpty(), backend)
            uri == "/api/v1/health" && method == "GET" -> jsonOk(JSONObject().put("status", "ready"))
            uri == "/api/v1/status" && method == "GET" -> jsonOk(backend.appStatus())
            uri == "/api/v1/diagnostics" && method == "GET" -> jsonOk(backend.connectionDiagnostics())
            uri == "/api/v1/timeline" && method == "GET" -> jsonOk(JSONObject().put("events", backend.timeline()))
            uri == "/api/v1/connections" && method == "GET" -> jsonOk(backend.activeConnections())
            uri == "/api/v1/logs" && method == "GET" -> {
                val limit = query["lines"]?.toIntOrNull()?.coerceIn(1, 300) ?: 100
                jsonOk(JSONObject().put("logs", backend.recentLogs(limit)))
            }
            uri == "/api/v1/profiles" && method == "GET" -> jsonOk(backend.profilesAndGroups())
            uri == "/api/v1/subscriptions" && method == "GET" -> jsonOk(JSONObject().put("subscriptions", backend.subscriptionDiagnostics()))
            uri == "/api/v1/actions/test" && method == "POST" -> {
                val req = parseJsonOrEmpty(body)
                val pid = req.optLong("profile_id", -1L).takeIf { it > 0 }
                jsonOk(backend.runUrlTest(pid))
            }
            uri == "/api/v1/actions/extended" && method == "POST" -> {
                val req = parseJsonOrEmpty(body)
                val pid = req.optLong("profile_id", -1L).takeIf { it > 0 }
                jsonOk(backend.runExtendedDiagnostics(pid))
            }
            uri == "/api/v1/actions/select" && method == "POST" -> {
                if (!backend.isRemoteControlAllowed()) return jsonError(403, "Remote control is disabled")
                val req = parseJsonOrEmpty(body)
                val pid = req.optLong("profile_id", -1L)
                if (pid <= 0) return jsonError(400, "profile_id must be positive")
                jsonOk(backend.selectProfile(pid, req.optBoolean("reload", true)))
            }
            uri == "/api/v1/actions/vpn" && method == "POST" -> {
                if (!backend.isRemoteControlAllowed()) return jsonError(403, "Remote control is disabled")
                val req = parseJsonOrEmpty(body)
                val action = req.optString("action", "").trim()
                if (action !in setOf("start", "stop", "reload", "reset_connections")) {
                    return jsonError(400, "Unsupported action")
                }
                jsonOk(backend.controlVpn(action))
            }
            uri == "/api/v1/actions/subscription" && method == "POST" -> {
                if (!backend.isRemoteControlAllowed()) return jsonError(403, "Remote control is disabled")
                val req = parseJsonOrEmpty(body)
                val gid = req.optLong("group_id", -1L)
                if (gid <= 0) return jsonError(400, "group_id must be positive")
                jsonOk(backend.updateSubscription(gid))
            }
            else -> jsonError(404, "Not found")
        }
    }

    private fun handleMcp(rawBody: String, backend: Backend): HttpResponseData {
        val req = runCatching { JSONObject(rawBody) }.getOrNull()
            ?: return jsonOk(mcpError(JSONObject.NULL, -32700, "Parse error"))
        val id = if (req.has("id")) req.get("id") else null
        val method = req.optString("method", "")
        if (method.isBlank()) {
            return jsonOk(mcpError(id ?: JSONObject.NULL, -32600, "Invalid Request"))
        }
        val params = req.optJSONObject("params") ?: JSONObject()
        if (id == null && method.startsWith("notifications/")) {
            return HttpResponseData(202, "application/json; charset=utf-8", "")
        }
        val responseId = id ?: JSONObject.NULL
        val result: JSONObject = when (method) {
            "initialize" -> JSONObject()
                .put("protocolVersion", MCP_PROTOCOL_VERSION)
                .put("serverInfo", JSONObject().put("name", "tunxbox-diagnostics").put("version", "1.0.0"))
                .put("capabilities", JSONObject()
                    .put("tools", JSONObject().put("listChanged", false))
                    .put("resources", JSONObject().put("subscribe", false).put("listChanged", false)))
            "ping" -> JSONObject()
            "tools/list" -> JSONObject().put("tools", toolDefinitions(backend.isRemoteControlAllowed()))
            "resources/list" -> JSONObject().put("resources", resourceDefinitions())
            "resources/read" -> {
                val rUri = params.optString("uri", "")
                val content = when (rUri) {
                    "tunxbox://status" -> backend.appStatus().toString(2)
                    "tunxbox://timeline" -> backend.timeline().toString(2)
                    "tunxbox://logs/recent" -> backend.recentLogs(150).toString(2)
                    else -> return jsonOk(mcpError(responseId, -32602, "Unknown resource: $rUri"))
                }
                JSONObject().put("contents", JSONArray().put(
                    JSONObject().put("uri", rUri).put("mimeType", "application/json").put("text", content)
                ))
            }
            "tools/call" -> {
                val toolName = params.optString("name", "")
                val args = params.optJSONObject("arguments") ?: JSONObject()
                return jsonOk(callTool(responseId, toolName, args, backend))
            }
            else -> return jsonOk(mcpError(responseId, -32601, "Method not found: $method"))
        }
        return jsonOk(JSONObject().put("jsonrpc", "2.0").put("id", responseId).put("result", result))
    }

    private fun callTool(id: Any, name: String, args: JSONObject, backend: Backend): JSONObject {
        val controlRequired = name in setOf("select_profile", "control_vpn", "update_subscription")
        if (controlRequired && !backend.isRemoteControlAllowed()) {
            return mcpToolResult(id, JSONObject().put("error", "Remote control is disabled by user settings"), isError = true)
        }
        val payload = try {
            when (name) {
                "get_app_status" -> backend.appStatus()
                "get_connection_diagnostics" -> backend.connectionDiagnostics()
                "get_active_connections" -> backend.activeConnections()
                "get_recent_logs" -> JSONObject().put("logs", backend.recentLogs(args.optInt("max_lines", 100).coerceIn(1, 300)))
                "list_profiles_and_groups" -> backend.profilesAndGroups()
                "get_subscription_diagnostics" -> JSONObject().put("subscriptions", backend.subscriptionDiagnostics())
                "run_url_test" -> backend.runUrlTest(args.optLong("profile_id", -1L).takeIf { it > 0 })
                "run_extended_diagnostics" -> backend.runExtendedDiagnostics(args.optLong("profile_id", -1L).takeIf { it > 0 })
                "select_profile" -> {
                    val pid = args.optLong("profile_id", -1L)
                    require(pid > 0) { "profile_id must be positive" }
                    backend.selectProfile(pid, args.optBoolean("reload", true))
                }
                "control_vpn" -> {
                    val action = args.optString("action", "").trim()
                    require(action in setOf("start", "stop", "reload", "reset_connections")) { "Unsupported action: $action" }
                    backend.controlVpn(action)
                }
                "update_subscription" -> {
                    val gid = args.optLong("group_id", -1L)
                    require(gid > 0) { "group_id must be positive" }
                    backend.updateSubscription(gid)
                }
                else -> return mcpError(id, -32602, "Unknown tool: $name")
            }
        } catch (e: Exception) {
            return mcpToolResult(id, JSONObject().put("error", DiagnosticLogRedactor.redactLine(e.message ?: e.javaClass.simpleName)), isError = true)
        }
        return mcpToolResult(id, payload, isError = false)
    }

    private fun mcpToolResult(id: Any, payload: JSONObject, isError: Boolean): JSONObject {
        val result = JSONObject()
            .put("content", JSONArray().put(JSONObject().put("type", "text").put("text", payload.toString(2))))
            .put("isError", isError)
        return JSONObject().put("jsonrpc", "2.0").put("id", id).put("result", result)
    }

    private fun mcpError(id: Any, code: Int, message: String): JSONObject =
        JSONObject().put("jsonrpc", "2.0").put("id", id)
            .put("error", JSONObject().put("code", code).put("message", message))

    private fun toolDefinitions(remoteControl: Boolean): JSONArray {
        fun schema(props: JSONObject = JSONObject(), required: List<String> = emptyList()) = JSONObject()
            .put("type", "object")
            .put("properties", props)
            .apply { if (required.isNotEmpty()) put("required", JSONArray(required)) }
        fun tool(name: String, desc: String, inputSchema: JSONObject = schema()) = JSONObject()
            .put("name", name).put("description", desc).put("inputSchema", inputSchema)

        val arr = JSONArray()
        arr.put(tool("get_app_status", "Get TunXBox version, VPN state, active/selected profile summary, network and settings"))
        arr.put(tool("get_connection_diagnostics", "Get latest connection diagnostic, :bg core snapshot, and lifecycle timeline"))
        arr.put(tool("get_active_connections", "Get active and recently closed connections tracked by sing-box core"))
        arr.put(tool("get_recent_logs", "Get sanitized core and neko.log entries", schema(
            JSONObject().put("max_lines", JSONObject().put("type", "integer").put("description", "Max log lines (1..300)"))
        )))
        arr.put(tool("list_profiles_and_groups", "List sanitized groups, profiles (id, name, type, ping), and failover order"))
        arr.put(tool("get_subscription_diagnostics", "Get last subscription update attempt results and NET_* error categories"))
        arr.put(tool("run_url_test", "Run active tunnel URL test or isolated profile URL test", schema(
            JSONObject().put("profile_id", JSONObject().put("type", "integer").put("description", "Optional profile ID for isolated test"))
        )))
        arr.put(tool("run_extended_diagnostics", "Run physical-network DNS/TCP/TLS and URL series diagnosis", schema(
            JSONObject().put("profile_id", JSONObject().put("type", "integer").put("description", "Optional target profile ID"))
        )))
        if (remoteControl) {
            arr.put(tool("select_profile", "Select profile by ID and optionally reload running VPN", schema(
                JSONObject()
                    .put("profile_id", JSONObject().put("type", "integer"))
                    .put("reload", JSONObject().put("type", "boolean")),
                listOf("profile_id")
            )))
            arr.put(tool("control_vpn", "Start, stop, reload VPN, or reset upstream connections", schema(
                JSONObject().put("action", JSONObject().put("type", "string").put("enum", JSONArray(listOf("start", "stop", "reload", "reset_connections")))),
                listOf("action")
            )))
            arr.put(tool("update_subscription", "Trigger subscription update for a subscription group ID", schema(
                JSONObject().put("group_id", JSONObject().put("type", "integer")),
                listOf("group_id")
            )))
        }
        return arr
    }

    private fun resourceDefinitions(): JSONArray = JSONArray()
        .put(JSONObject().put("uri", "tunxbox://status").put("name", "TunXBox Status").put("mimeType", "application/json"))
        .put(JSONObject().put("uri", "tunxbox://timeline").put("name", "Connection Timeline").put("mimeType", "application/json"))
        .put(JSONObject().put("uri", "tunxbox://logs/recent").put("name", "Recent Sanitized Logs").put("mimeType", "application/json"))

    private fun parseJsonOrEmpty(raw: String?): JSONObject =
        if (raw.isNullOrBlank()) JSONObject() else runCatching { JSONObject(raw) }.getOrDefault(JSONObject())

    private fun jsonOk(obj: JSONObject) = HttpResponseData(200, "application/json; charset=utf-8", obj.toString())
    private fun jsonError(status: Int, msg: String) =
        HttpResponseData(status, "application/json; charset=utf-8", JSONObject().put("error", msg).toString())
}
