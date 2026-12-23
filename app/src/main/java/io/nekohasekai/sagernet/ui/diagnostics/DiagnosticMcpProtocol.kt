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
    const val MAX_MCP_BODY_BYTES = 2 * 1024 * 1024
    const val MCP_PROTOCOL_VERSION = "2024-11-05"

    private const val IMAGE_PAYLOAD_KEY = "_mcp_image_base64"

    private val REMOTE_CONTROL_TOOLS = setOf(
        "select_profile",
        "control_vpn",
        "update_subscription",
        "perform_ui_action",
        "create_byedpi_standalone",
        "configure_profile_byedpi",
        "tune_byedpi_profile",
        "run_group_quality_check",
        "configure_auto_failover",
        "configure_tv_overlay",
        "update_runtime_settings",
        "manage_profile",
        "upload_apk_update",
        "run_diagnostic_sandbox",
        "run_cli",
        "configure_ru_protection",
        "configure_direct_domains",
    )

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
        fun recentLogs(maxLines: Int, source: String = "all"): JSONArray
        fun profilesAndGroups(): JSONObject
        fun subscriptionDiagnostics(): JSONArray
        fun runUrlTest(profileId: Long?): JSONObject
        fun runExtendedDiagnostics(profileId: Long?): JSONObject
        fun selectProfile(profileId: Long, reload: Boolean): JSONObject
        fun controlVpn(action: String): JSONObject
        fun updateSubscription(groupId: Long): JSONObject
        fun configureSubscription(
            groupId: Long,
            autoUpdate: Boolean? = null,
            autoUpdateDelayMinutes: Int? = null,
            fetchNow: Boolean = true,
        ): JSONObject = updateSubscription(groupId)
        fun getUiState(): JSONObject
        fun captureUiScreenshot(): JSONObject
        fun getByeDpiStatus(): JSONObject
        fun getProfileDetails(profileId: Long): JSONObject
        fun performUiAction(action: String, arg: String?, index: Int): JSONObject
        fun createByeDpiStandalone(groupId: Long?, presetId: String?, select: Boolean, connect: Boolean): JSONObject
        fun configureProfileByeDpi(profileId: Long, mode: String, reload: Boolean): JSONObject
        fun tuneByeDpiProfile(profileId: Long?, groupId: Long?, quickMode: Boolean): JSONObject
        fun runGroupQualityCheck(groupId: Long?, profileId: Long?, measureSpeed: Boolean): JSONObject
        fun configureAutoFailover(enabled: Boolean?, profileIds: List<Long>?, useRecommendedOrder: Boolean, smartRanking: Boolean? = null, rerankNow: Boolean = false): JSONObject
        fun configureTvOverlay(mode: String?, testBanner: Boolean, durationSeconds: Int? = null): JSONObject
        fun updateRuntimeSettings(settings: JSONObject): JSONObject
        fun manageProfile(action: String, args: JSONObject): JSONObject
        fun uploadApkUpdate(args: JSONObject): JSONObject
        fun runDiagnosticSandbox(args: JSONObject): JSONObject
        fun runCli(args: JSONObject): JSONObject
        fun appTelemetry(action: String = "summary", args: JSONObject = JSONObject()): JSONObject = JSONObject()
        fun configureRuProtection(args: JSONObject): JSONObject = JSONObject()
        fun configureDirectDomains(args: JSONObject): JSONObject = JSONObject()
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

    fun authorizeRequest(
        headers: Map<String, String>,
        remoteIp: String?,
        expectedPort: Int,
        expectedToken: String,
    ): HttpResponseData? {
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
        if (!tokenMatches(expectedToken, headers)) {
            return jsonError(401, "Missing or invalid Bearer token")
        }
        return null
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
        if (uri == "/" && method == "GET") {
            if (!isAllowedClientIp(remoteIp)) return jsonError(403, "LAN or localhost access only")
            val hostHeader = headers["host"]
            if (!isAllowedHostHeader(hostHeader, expectedPort)) return jsonError(403, "Invalid host")
            if (!isAllowedOrigin(headers["origin"], hostHeader)) return jsonError(403, "Cross-origin access denied")
            return HttpResponseData(200, "text/html; charset=utf-8", dashboardHtml())
        }
        authorizeRequest(headers, remoteIp, expectedPort, expectedToken)?.let { return it }
        return try {
            when {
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
                uri == "/api/v1/ui/state" && method == "GET" -> jsonOk(backend.getUiState())
                uri == "/api/v1/byedpi" && method == "GET" -> jsonOk(backend.getByeDpiStatus())
                uri == "/api/v1/telemetry" && method == "GET" -> jsonOk(backend.appTelemetry("summary"))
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
                uri == "/api/v1/actions/sandbox" && method == "POST" -> {
                    if (!backend.isRemoteControlAllowed()) return jsonError(403, "Remote control is disabled")
                    val req = parseJsonOrEmpty(body)
                    jsonOk(backend.runDiagnosticSandbox(req))
                }
                uri == "/api/v1/cli" && method == "POST" -> {
                    if (!backend.isRemoteControlAllowed()) return jsonError(403, "Remote control is disabled")
                    val req = parseJsonOrEmpty(body)
                    jsonOk(backend.runCli(req))
                }
                uri == "/api/v1/actions/direct_domains" && method == "POST" -> {
                    if (!backend.isRemoteControlAllowed()) return jsonError(403, "Remote control is disabled")
                    val req = parseJsonOrEmpty(body)
                    jsonOk(backend.configureDirectDomains(req))
                }
                else -> jsonError(404, "Not found")
            }
        } catch (t: Throwable) {
            jsonError(500, DiagnosticLogRedactor.redactLine(t.message ?: t.javaClass.simpleName))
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
                .put("serverInfo", JSONObject().put("name", "tunxbox-diagnostics").put("version", "1.1.0"))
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
                    "tunxbox://ui/state" -> backend.getUiState().toString(2)
                    "tunxbox://byedpi/status" -> backend.getByeDpiStatus().toString(2)
                    "tunxbox://telemetry" -> backend.appTelemetry("summary").toString(2)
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
        if (name in REMOTE_CONTROL_TOOLS && !backend.isRemoteControlAllowed()) {
            return mcpToolResult(id, JSONObject().put("error", "Remote control is disabled by user settings"), isError = true)
        }
        val payload = try {
            when (name) {
                "get_app_status" -> backend.appStatus()
                "get_connection_diagnostics" -> backend.connectionDiagnostics()
                "get_active_connections" -> backend.activeConnections()
                "get_recent_logs" -> {
                    val limit = when {
                        args.has("max_lines") -> args.optInt("max_lines", 100)
                        args.has("lines") -> args.optInt("lines", 100)
                        else -> 100
                    }.coerceIn(1, 300)
                    val source = args.optString("source", "all").ifBlank { "all" }
                    JSONObject().put("logs", backend.recentLogs(limit, source))
                }
                "list_profiles_and_groups" -> backend.profilesAndGroups()
                "get_subscription_diagnostics" -> JSONObject().put("subscriptions", backend.subscriptionDiagnostics())
                "run_url_test" -> backend.runUrlTest(args.optLong("profile_id", -1L).takeIf { it > 0 })
                "run_extended_diagnostics" -> backend.runExtendedDiagnostics(args.optLong("profile_id", -1L).takeIf { it > 0 })
                "get_ui_state" -> backend.getUiState()
                "capture_ui_screenshot" -> backend.captureUiScreenshot()
                "get_byedpi_status" -> backend.getByeDpiStatus()
                "get_app_telemetry" -> backend.appTelemetry("summary", args)
                "get_profile_details" -> {
                    val pid = args.optLong("profile_id", -1L)
                    require(pid > 0) { "profile_id must be positive" }
                    backend.getProfileDetails(pid)
                }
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
                    val autoUpdate = if (args.has("auto_update") && !args.isNull("auto_update")) args.optBoolean("auto_update") else null
                    val delayMin = if (args.has("auto_update_delay_minutes") && !args.isNull("auto_update_delay_minutes")) {
                        args.optInt("auto_update_delay_minutes")
                    } else null
                    val fetchNow = args.optBoolean("fetch_now", true)
                    backend.configureSubscription(gid, autoUpdate, delayMin, fetchNow)
                }
                "perform_ui_action" -> {
                    val action = args.optString("action", "").trim()
                    require(action.isNotBlank()) { "action is required" }
                    backend.performUiAction(
                        action = action,
                        arg = args.optString("arg", "").takeIf { it.isNotBlank() },
                        index = args.optInt("index", 0),
                    )
                }
                "create_byedpi_standalone" -> {
                    backend.createByeDpiStandalone(
                        groupId = args.optLong("group_id", -1L).takeIf { it > 0 },
                        presetId = args.optString("preset_id", "").takeIf { it.isNotBlank() },
                        select = args.optBoolean("select", true),
                        connect = args.optBoolean("connect", false),
                    )
                }
                "configure_profile_byedpi" -> {
                    val pid = args.optLong("profile_id", -1L)
                    require(pid > 0) { "profile_id must be positive" }
                    val mode = args.optString("mode", "").trim()
                    require(mode.isNotBlank()) { "mode is required" }
                    backend.configureProfileByeDpi(pid, mode, args.optBoolean("reload", true))
                }
                "tune_byedpi_profile" -> {
                    backend.tuneByeDpiProfile(
                        profileId = args.optLong("profile_id", -1L).takeIf { it > 0 },
                        groupId = args.optLong("group_id", -1L).takeIf { it > 0 },
                        quickMode = args.optBoolean("quick_mode", true),
                    )
                }
                "run_group_quality_check" -> {
                    backend.runGroupQualityCheck(
                        groupId = args.optLong("group_id", -1L).takeIf { it > 0 },
                        profileId = args.optLong("profile_id", -1L).takeIf { it > 0 },
                        measureSpeed = args.optBoolean("measure_speed", true),
                    )
                }
                "configure_auto_failover" -> {
                    val enabled = if (args.has("enabled")) args.getBoolean("enabled") else null
                    val smartRanking = if (args.has("smart_ranking")) args.getBoolean("smart_ranking") else null
                    val ids = args.optJSONArray("profile_ids")?.let { arr ->
                        (0 until arr.length()).mapNotNull { i -> arr.optLong(i, -1L).takeIf { it > 0 } }
                    }
                    backend.configureAutoFailover(
                        enabled = enabled,
                        profileIds = ids,
                        useRecommendedOrder = args.optBoolean("use_recommended_order", false),
                        smartRanking = smartRanking,
                        rerankNow = args.optBoolean("rerank_now", false),
                    )
                }
                "configure_tv_overlay" -> {
                    val dur = if (args.has("duration_seconds")) args.getInt("duration_seconds") else null
                    backend.configureTvOverlay(
                        mode = args.optString("mode", "").takeIf { it.isNotBlank() },
                        testBanner = args.optBoolean("test_banner", false),
                        durationSeconds = dur,
                    )
                }
                "update_runtime_settings" -> backend.updateRuntimeSettings(args)
                "manage_profile" -> {
                    val action = args.optString("action", "").trim()
                    require(action in setOf("import_link", "rename", "delete", "clear_errors")) { "Unsupported action: $action" }
                    backend.manageProfile(action, args)
                }
                "upload_apk_update" -> backend.uploadApkUpdate(args)
                "run_diagnostic_sandbox" -> backend.runDiagnosticSandbox(args)
                "run_cli" -> backend.runCli(args)
                "configure_ru_protection" -> backend.configureRuProtection(args)
                "configure_direct_domains" -> backend.configureDirectDomains(args)
                else -> return mcpError(id, -32602, "Unknown tool: $name")
            }
        } catch (t: Throwable) {
            return mcpToolResult(
                id,
                JSONObject().put("error", DiagnosticLogRedactor.redactLine(t.message ?: t.javaClass.simpleName)),
                isError = true,
            )
        }
        val toolErrored = payload.has("error") && !payload.optBoolean("accepted", true)
        return mcpToolResult(id, payload, isError = toolErrored)
    }

    private fun mcpToolResult(id: Any, payload: JSONObject, isError: Boolean): JSONObject {
        val content = JSONArray()
        val copy = JSONObject(payload.toString())
        val imageBase64 = copy.optString(IMAGE_PAYLOAD_KEY, "")
        if (imageBase64.isNotBlank()) {
            copy.remove(IMAGE_PAYLOAD_KEY)
            content.put(
                JSONObject()
                    .put("type", "image")
                    .put("data", imageBase64)
                    .put("mimeType", copy.optString("mimeType", "image/png"))
            )
        }
        content.put(JSONObject().put("type", "text").put("text", copy.toString(2)))
        val result = JSONObject()
            .put("content", content)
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
        arr.put(tool("get_recent_logs", "Get sanitized crash, core, neko.log, byedpi, structured events, timeline, and app logcat entries", schema(
            JSONObject()
                .put("max_lines", JSONObject().put("type", "integer").put("description", "Max log lines (1..300)"))
                .put("source", JSONObject().put("type", "string").put("enum", JSONArray(listOf("all", "crash", "core", "neko", "byedpi", "events", "logcat", "timeline"))))
        )))
        arr.put(tool("list_profiles_and_groups", "List sanitized groups, profiles (id, name, type, ping), and failover order"))
        arr.put(tool("get_subscription_diagnostics", "Get last subscription update attempt results and NET_* error categories"))
        arr.put(tool("run_url_test", "Run active tunnel URL test or isolated profile URL test", schema(
            JSONObject().put("profile_id", JSONObject().put("type", "integer").put("description", "Optional profile ID for isolated test"))
        )))
        arr.put(tool("run_extended_diagnostics", "Run physical-network DNS/TCP/TLS and URL series diagnosis", schema(
            JSONObject().put("profile_id", JSONObject().put("type", "integer").put("description", "Optional target profile ID"))
        )))
        arr.put(tool("get_ui_state", "Inspect foreground Activity, TV/phone mode, focused view, and open dialogs"))
        arr.put(tool("get_app_telemetry", "Get per-app network audit stats, STUN/DoH/multicast/IP-check/RU telemetry events, and auto-excluded app badges"))
        arr.put(tool("capture_ui_screenshot", "Capture PNG screenshot of active TunXBox window and open dialogs"))
        arr.put(tool("get_byedpi_status", "List ByeDPI presets, standalone profile ID, and per-profile ByeDPI configs"))
        arr.put(tool("get_profile_details", "Inspect sanitized config structure, transport, TLS/REALITY, and ByeDPI preset for a profile", schema(
            JSONObject().put("profile_id", JSONObject().put("type", "integer")),
            listOf("profile_id")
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
            arr.put(tool("update_subscription", "Trigger subscription update and/or configure auto-update schedule for a subscription group ID", schema(
                JSONObject()
                    .put("group_id", JSONObject().put("type", "integer"))
                    .put("auto_update", JSONObject().put("type", "boolean"))
                    .put("auto_update_delay_minutes", JSONObject().put("type", "integer"))
                    .put("fetch_now", JSONObject().put("type", "boolean")),
                listOf("group_id")
            )))
            arr.put(tool("perform_ui_action", "Drive foreground TunXBox UI: open dialogs/screens, send DPAD keys, or click dialog buttons/items", schema(
                JSONObject()
                    .put("action", JSONObject().put("type", "string").put("description", "Action name (open_byedpi_dialog, open_tv_overlay_dialog, open_auto_failover_dialog, open_lan_mcp, open_settings, open_profile_actions, open_group_actions, click_tv_tile, dpad, dialog_click, dismiss_dialog, refresh_ui, switch_ui_mode, open_home)"))
                    .put("arg", JSONObject().put("type", "string").put("description", "Optional key name (UP/DOWN/LEFT/RIGHT/CENTER/BACK), dialog role (positive/negative/neutral/item), mode (tv/phone), or ID"))
                    .put("index", JSONObject().put("type", "integer").put("description", "Item index for dialog_click item")),
                listOf("action")
            )))
            arr.put(tool("create_byedpi_standalone", "Create or return local standalone ByeDPI profile (no VPN), optionally selecting/connecting it", schema(
                JSONObject()
                    .put("group_id", JSONObject().put("type", "integer"))
                    .put("preset_id", JSONObject().put("type", "string"))
                    .put("select", JSONObject().put("type", "boolean"))
                    .put("connect", JSONObject().put("type", "boolean"))
            )))
            arr.put(tool("configure_profile_byedpi", "Set ByeDPI mode (off, auto, or preset ID) for a profile and optionally reload active VPN", schema(
                JSONObject()
                    .put("profile_id", JSONObject().put("type", "integer"))
                    .put("mode", JSONObject().put("type", "string"))
                    .put("reload", JSONObject().put("type", "boolean")),
                listOf("profile_id", "mode")
            )))
            arr.put(tool("tune_byedpi_profile", "Run speed-verified ByeDPI auto-tuning on a single profile or background group tune", schema(
                JSONObject()
                    .put("profile_id", JSONObject().put("type", "integer"))
                    .put("group_id", JSONObject().put("type", "integer"))
                    .put("quick_mode", JSONObject().put("type", "boolean"))
            )))
            arr.put(tool("run_group_quality_check", "Run group quality check or single-profile URL + speed benchmark", schema(
                JSONObject()
                    .put("group_id", JSONObject().put("type", "integer"))
                    .put("profile_id", JSONObject().put("type", "integer"))
                    .put("measure_speed", JSONObject().put("type", "boolean"))
            )))
            arr.put(tool("configure_auto_failover", "Enable/disable TV auto-failover, toggle smart quality+speed ranking, or re-rank checked profiles", schema(
                JSONObject()
                    .put("enabled", JSONObject().put("type", "boolean"))
                    .put("profile_ids", JSONObject().put("type", "array").put("items", JSONObject().put("type", "integer")))
                    .put("use_recommended_order", JSONObject().put("type", "boolean"))
                    .put("smart_ranking", JSONObject().put("type", "boolean"))
                    .put("rerank_now", JSONObject().put("type", "boolean"))
            )))
            arr.put(tool("configure_tv_overlay", "Configure TV status overlay mode (off, alerts_only, all), banner/toast duration_seconds (2..15, default 5), and test banner", schema(
                JSONObject()
                    .put("mode", JSONObject().put("type", "string").put("enum", JSONArray(listOf("off", "alerts_only", "all"))))
                    .put("duration_seconds", JSONObject().put("type", "integer"))
                    .put("test_banner", JSONObject().put("type", "boolean"))
            )))
            arr.put(tool("update_runtime_settings", "Update log_level, overlay_duration_seconds, enable_fake_dns, allow_lan_access, bypass_lan, mtu, ipv6_mode, enable_dns_routing, ru_protection, global_exit_proxy_enabled, global_exit_proxy_id, app_monitor_enabled, or app_monitor_auto_exclude_ru", schema(
                JSONObject()
                    .put("log_level", JSONObject().put("type", "integer"))
                    .put("overlay_duration_seconds", JSONObject().put("type", "integer"))
                    .put("enable_fake_dns", JSONObject().put("type", "boolean"))
                    .put("allow_lan_access", JSONObject().put("type", "boolean"))
                    .put("bypass_lan", JSONObject().put("type", "boolean"))
                    .put("mtu", JSONObject().put("type", "integer"))
                    .put("ipv6_mode", JSONObject().put("type", "integer"))
                    .put("enable_dns_routing", JSONObject().put("type", "boolean"))
                    .put("ru_protection", JSONObject().put("type", "boolean"))
                    .put("global_exit_proxy_enabled", JSONObject().put("type", "boolean"))
                    .put("global_exit_proxy_id", JSONObject().put("type", "integer"))
                    .put("app_monitor_enabled", JSONObject().put("type", "boolean"))
                    .put("app_monitor_auto_exclude_ru", JSONObject().put("type", "boolean"))
                    .put("reload", JSONObject().put("type", "boolean"))
            )))
            arr.put(tool("manage_profile", "Import profile link, rename/delete profile, or clear diagnostic errors", schema(
                JSONObject()
                    .put("action", JSONObject().put("type", "string").put("enum", JSONArray(listOf("import_link", "rename", "delete", "clear_errors"))))
                    .put("link", JSONObject().put("type", "string"))
                    .put("profile_id", JSONObject().put("type", "integer"))
                    .put("group_id", JSONObject().put("type", "integer"))
                    .put("name", JSONObject().put("type", "string")),
                listOf("action")
            )))
            arr.put(tool("upload_apk_update", "Transfer and verify a signed TunXBox APK update from smartphone/LAN (chunked start/append/finish or LAN/GitHub pull_url or HTTP stream status) and launch Android installer", schema(
                JSONObject()
                    .put("action", JSONObject().put("type", "string").put("enum", JSONArray(listOf("status", "start", "append", "finish", "pull_url"))))
                    .put("session_id", JSONObject().put("type", "string"))
                    .put("file_name", JSONObject().put("type", "string"))
                    .put("total_size", JSONObject().put("type", "integer"))
                    .put("offset", JSONObject().put("type", "integer"))
                    .put("chunk_base64", JSONObject().put("type", "string"))
                    .put("sha256", JSONObject().put("type", "string"))
                    .put("url", JSONObject().put("type", "string"))
                    .put("install", JSONObject().put("type", "boolean")),
                listOf("action")
            )))
            arr.put(tool("run_diagnostic_sandbox", "Run allowlisted on-device diagnostic sandbox probes (runtime_env, dns_lookup, tcp_tls_probe, url_probe, byedpi_probe, inspect_built_config, protocol_matrix_benchmark, ip_leak_check)", schema(
                JSONObject()
                    .put("action", JSONObject().put("type", "string").put("enum", JSONArray(DiagnosticSandboxPolicy.ALLOWED_ACTIONS.sorted())))
                    .put("host", JSONObject().put("type", "string"))
                    .put("port", JSONObject().put("type", "integer"))
                    .put("tls", JSONObject().put("type", "boolean"))
                    .put("sni", JSONObject().put("type", "string"))
                    .put("alpn", JSONObject().put("type", "string"))
                    .put("via_socks_port", JSONObject().put("type", "integer"))
                    .put("url", JSONObject().put("type", "string"))
                    .put("urls", JSONObject().put("type", "array").put("items", JSONObject().put("type", "string")))
                    .put("via", JSONObject().put("type", "string").put("enum", JSONArray(listOf("direct", "active_tunnel", "socks_port", "isolated_profile"))))
                    .put("socks_port", JSONObject().put("type", "integer"))
                    .put("profile_id", JSONObject().put("type", "integer"))
                    .put("profile_ids", JSONObject().put("type", "array").put("items", JSONObject().put("type", "integer")))
                    .put("preset_id", JSONObject().put("type", "string"))
                    .put("bye_dpi_preset", JSONObject().put("type", "string"))
                    .put("args", JSONObject().put("type", "array").put("items", JSONObject().put("type", "string")))
                    .put("for_test", JSONObject().put("type", "boolean"))
                    .put("timeout_ms", JSONObject().put("type", "integer"))
                    .put("read_body_bytes", JSONObject().put("type", "integer"))
                    .put("measure_speed", JSONObject().put("type", "boolean"))
                    .put("include_ru_probe", JSONObject().put("type", "boolean")),
                listOf("action")
            )))
            arr.put(tool("run_cli", "Execute any TunXBox CLI command or multi-line script with variables, loops, saved scripts, and structured output", schema(
                JSONObject()
                    .put("command", JSONObject().put("type", "string").put("description", "Single CLI command (e.g. 'status', 'byedpi probe --preset tls_split', 'events 40')"))
                    .put("script", JSONObject().put("type", "string").put("description", "Multi-line TunXBox script with variables/sleep/repeat/script save|run"))
                    .put("stop_on_error", JSONObject().put("type", "boolean"))
                    .put("env", JSONObject().put("type", "object")),
            )))
            arr.put(tool("configure_ru_protection", "Configure RU Protection, Global Static-IP Exit VPS, per-app RU exclusions, and App Telemetry auto-promotion", schema(
                JSONObject()
                    .put("enabled", JSONObject().put("type", "boolean"))
                    .put("monitor_enabled", JSONObject().put("type", "boolean"))
                    .put("auto_exclude_ru", JSONObject().put("type", "boolean"))
                    .put("exclude_packages", JSONObject().put("type", "array").put("items", JSONObject().put("type", "string")))
                    .put("include_packages", JSONObject().put("type", "array").put("items", JSONObject().put("type", "string")))
                    .put("rescan_catalog", JSONObject().put("type", "boolean"))
                    .put("clear_telemetry", JSONObject().put("type", "boolean"))
                    .put("global_exit_proxy_enabled", JSONObject().put("type", "boolean"))
                    .put("global_exit_proxy_id", JSONObject().put("type", "integer"))
                    .put("reload", JSONObject().put("type", "boolean")),
            )))
            arr.put(tool("configure_direct_domains", "List, add, remove, set, or clear custom domains routed directly bypassing VPN, optionally scoped to specific Android packages (e.g. TubePilot RU sites / captcha alignment)", schema(
                JSONObject()
                    .put("action", JSONObject().put("type", "string").put("enum", JSONArray(listOf("list", "add", "remove", "set", "clear"))))
                    .put("domains", JSONObject().put("type", "array").put("items", JSONObject().put("type", "string")))
                    .put("packages", JSONObject().put("type", "array").put("items", JSONObject().put("type", "string")))
                    .put("rule_name", JSONObject().put("type", "string"))
                    .put("enable_ru_protection", JSONObject().put("type", "boolean"))
                    .put("reload", JSONObject().put("type", "boolean")),
            )))
        }
        return arr
    }

    private fun resourceDefinitions(): JSONArray = JSONArray()
        .put(JSONObject().put("uri", "tunxbox://status").put("name", "TunXBox Status").put("mimeType", "application/json"))
        .put(JSONObject().put("uri", "tunxbox://timeline").put("name", "Connection Timeline").put("mimeType", "application/json"))
        .put(JSONObject().put("uri", "tunxbox://logs/recent").put("name", "Recent Sanitized Logs").put("mimeType", "application/json"))
        .put(JSONObject().put("uri", "tunxbox://ui/state").put("name", "Foreground UI State").put("mimeType", "application/json"))
        .put(JSONObject().put("uri", "tunxbox://byedpi/status").put("name", "ByeDPI Presets and Profiles").put("mimeType", "application/json"))
        .put(JSONObject().put("uri", "tunxbox://telemetry").put("name", "Per-App Network Telemetry and RU Exclusions").put("mimeType", "application/json"))

    private fun parseJsonOrEmpty(raw: String?): JSONObject =
        if (raw.isNullOrBlank()) JSONObject() else runCatching { JSONObject(raw) }.getOrDefault(JSONObject())

    private fun jsonOk(obj: JSONObject) = HttpResponseData(200, "application/json; charset=utf-8", obj.toString())
    private fun jsonError(status: Int, msg: String) =
        HttpResponseData(status, "application/json; charset=utf-8", JSONObject().put("error", msg).toString())
}
