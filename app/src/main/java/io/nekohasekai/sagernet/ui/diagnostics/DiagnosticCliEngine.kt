package io.nekohasekai.sagernet.ui.diagnostics

import io.nekohasekai.sagernet.database.DataStore
import org.json.JSONArray
import org.json.JSONObject

/**
 * Unified command-line interpreter and multi-line script runner for TunXBox.
 * Shared identically by the in-app CLI console, MCP `run_cli`, HTTP `POST /api/v1/cli`,
 * and pure-JVM unit tests.
 */
object DiagnosticCliEngine {
    private const val SCRIPTS_KEY = "tunxbox_cli_scripts_v1"

    interface ScriptStore {
        fun listNames(): List<String>
        fun get(name: String): String?
        fun save(name: String, body: String)
        fun delete(name: String): Boolean
    }

    object DataStoreScriptStore : ScriptStore {
        private val lock = Any()

        private fun loadMap(): LinkedHashMap<String, String> {
            val raw = runCatching { DataStore.configurationStore.getString(SCRIPTS_KEY) }.getOrNull().orEmpty()
            val out = LinkedHashMap<String, String>()
            if (raw.isBlank()) return out
            val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return out
            obj.keys().forEach { k -> out[k] = obj.optString(k, "") }
            return out
        }

        private fun saveMap(map: Map<String, String>) {
            val obj = JSONObject()
            map.forEach { (k, v) -> obj.put(k, v) }
            DataStore.configurationStore.putString(SCRIPTS_KEY, obj.toString())
        }

        override fun listNames(): List<String> = synchronized(lock) { loadMap().keys.sorted() }
        override fun get(name: String): String? = synchronized(lock) { loadMap()[name] }
        override fun save(name: String, body: String) = synchronized(lock) {
            val map = loadMap()
            require(map.size < 32 || map.containsKey(name)) { "Script store limit reached (max 32)" }
            map[name] = body
            saveMap(map)
        }

        override fun delete(name: String): Boolean = synchronized(lock) {
            val map = loadMap()
            val removed = map.remove(name) != null
            if (removed) saveMap(map)
            removed
        }
    }

    fun tokenize(line: String): List<String> {
        val tokens = mutableListOf<String>()
        val cur = StringBuilder()
        var inSingle = false
        var inDouble = false
        var escaping = false
        var hasToken = false

        for (ch in line) {
            when {
                escaping -> {
                    when (ch) {
                        'n' -> cur.append('\n')
                        'r' -> cur.append('\r')
                        't' -> cur.append('\t')
                        else -> cur.append(ch)
                    }
                    escaping = false
                    hasToken = true
                }
                ch == '\\' && !inSingle -> {
                    escaping = true
                    hasToken = true
                }
                ch == '\'' && !inDouble -> {
                    inSingle = !inSingle
                    hasToken = true
                }
                ch == '"' && !inSingle -> {
                    inDouble = !inDouble
                    hasToken = true
                }
                ch == '#' && !inSingle && !inDouble && !hasToken -> break
                ch.isWhitespace() && !inSingle && !inDouble -> {
                    if (hasToken) {
                        tokens.add(cur.toString())
                        cur.setLength(0)
                        hasToken = false
                    }
                }
                else -> {
                    cur.append(ch)
                    hasToken = true
                }
            }
        }
        require(!inSingle && !inDouble) { "Unclosed quote in CLI command" }
        if (hasToken) tokens.add(cur.toString())
        return tokens
    }

    fun expandVariables(text: String, vars: Map<String, String>): String {
        val regex = Regex("""\$\{([A-Za-z_][A-Za-z0-9_]*)\}|\$([A-Za-z_][A-Za-z0-9_]*)""")
        return regex.replace(text) { m ->
            val key = m.groupValues[1].ifEmpty { m.groupValues[2] }
            vars[key] ?: ""
        }
    }

    fun execute(
        backend: DiagnosticMcpProtocol.Backend,
        args: JSONObject,
        scriptStore: ScriptStore = DataStoreScriptStore,
    ): JSONObject {
        val rawScript = args.optString("script", "").ifBlank { args.optString("command", "") }
        require(rawScript.isNotBlank()) { "command or script is required" }
        val stopOnError = args.optBoolean("stop_on_error", false)
        val vars = LinkedHashMap<String, String>()
        args.optJSONObject("env")?.let { envObj ->
            envObj.keys().forEach { k -> vars[k] = envObj.optString(k, "") }
        }

        val startedAt = System.currentTimeMillis()
        val outputs = mutableListOf<String>()
        val results = JSONArray()
        var exitCode = 0
        var executedCount = 0

        val rawLines = rawScript.lines()
        for (rawLine in rawLines) {
            val trimmed = rawLine.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) continue
            val expanded = expandVariables(trimmed, vars)
            val parsedResult = runCatching { tokenize(expanded) }
            if (parsedResult.isFailure) {
                val err = parsedResult.exceptionOrNull()
                exitCode = 2
                outputs += "ERR: ${err?.message}"
                results.put(JSONObject().put("line", trimmed).put("ok", false).put("error", err?.message))
                if (stopOnError) break
                continue
            }
            val tokens = parsedResult.getOrNull().orEmpty()
            if (tokens.isEmpty()) continue
            executedCount++

            val lineResult = executeTokens(backend, tokens, vars, scriptStore, stopOnError, outputs)
            results.put(lineResult)
            if (!lineResult.optBoolean("ok", true)) {
                exitCode = 1
                if (stopOnError) break
            }
        }

        return JSONObject()
            .put("ok", exitCode == 0)
            .put("exitCode", exitCode)
            .put("linesExecuted", executedCount)
            .put("durationMs", (System.currentTimeMillis() - startedAt).coerceAtLeast(1L))
            .put("output", outputs.joinToString("\n"))
            .put("results", results)
    }

    private fun executeTokens(
        backend: DiagnosticMcpProtocol.Backend,
        tokens: List<String>,
        vars: MutableMap<String, String>,
        scriptStore: ScriptStore,
        stopOnError: Boolean,
        outputs: MutableList<String>,
    ): JSONObject {
        val cmd = tokens.first()
        val eqIdx = cmd.indexOf('=')
        if (eqIdx > 0 && cmd.substring(0, eqIdx).matches(Regex("[A-Za-z_][A-Za-z0-9_]*")) && tokens.size == 1) {
            val k = cmd.substring(0, eqIdx)
            val v = cmd.substring(eqIdx + 1)
            vars[k] = v
            return okLine(tokens, JSONObject().put("var", k).put("value", v), outputs, null)
        }

        return try {
            when (cmd.lowercase()) {
                "help", "?" -> {
                    val helpText = buildHelpText()
                    outputs += helpText
                    JSONObject().put("command", cmd).put("ok", true).put("text", helpText)
                }
                "echo" -> {
                    val msg = tokens.drop(1).joinToString(" ")
                    outputs += msg
                    JSONObject().put("command", cmd).put("ok", true).put("text", msg)
                }
                "set" -> {
                    val spec = tokens.drop(1).joinToString(" ")
                    val idx = spec.indexOf('=')
                    require(idx > 0) { "Usage: set KEY=VALUE" }
                    val k = spec.substring(0, idx).trim()
                    val v = spec.substring(idx + 1)
                    vars[k] = v
                    okLine(tokens, JSONObject().put("var", k).put("value", v), outputs, "$k=$v")
                }
                "sleep" -> {
                    val ms = (tokens.getOrNull(1)?.toLongOrNull() ?: 500L).coerceIn(10L, 15_000L)
                    Thread.sleep(ms)
                    okLine(tokens, JSONObject().put("sleptMs", ms), outputs, "slept ${ms}ms")
                }
                "repeat" -> {
                    val count = (tokens.getOrNull(1)?.toIntOrNull() ?: 1).coerceIn(1, 20)
                    val inner = tokens.drop(2)
                    require(inner.isNotEmpty()) { "Usage: repeat <count> <command...>" }
                    val iterArr = JSONArray()
                    var allOk = true
                    for (i in 1..count) {
                        vars["LOOP_INDEX"] = i.toString()
                        val sub = executeTokens(backend, inner, vars, scriptStore, stopOnError, outputs)
                        iterArr.put(sub)
                        if (!sub.optBoolean("ok", true)) {
                            allOk = false
                            if (stopOnError) break
                        }
                    }
                    JSONObject().put("command", cmd).put("ok", allOk).put("iterations", iterArr)
                }
                "status" -> jsonCmd(tokens, backend.appStatus(), outputs)
                "conn", "connections" -> jsonCmd(tokens, backend.activeConnections(), outputs)
                "diagnostics", "diag" -> {
                    val pid = tokens.getOrNull(1)?.toLongOrNull()
                    val res = if (pid != null) backend.runExtendedDiagnostics(pid) else backend.connectionDiagnostics()
                    jsonCmd(tokens, res, outputs)
                }
                "subscriptions", "subs" -> {
                    val subCmd = tokens.getOrNull(1)?.lowercase()
                    when (subCmd) {
                        "update" -> {
                            val gid = tokens.getOrNull(2)?.toLongOrNull() ?: error("Usage: subscriptions update <group_id>")
                            jsonCmd(tokens, backend.updateSubscription(gid), outputs)
                        }
                        "auto" -> {
                            val gid = tokens.getOrNull(2)?.toLongOrNull() ?: error("Usage: subscriptions auto <group_id> <on|off> [delay_min]")
                            val mode = tokens.getOrNull(3)?.lowercase() ?: error("Usage: subscriptions auto <group_id> <on|off> [delay_min]")
                            val enabled = when (mode) {
                                "on", "true", "1" -> true
                                "off", "false", "0" -> false
                                else -> error("Expected on|off")
                            }
                            val delayMin = tokens.getOrNull(4)?.toIntOrNull()
                            jsonCmd(tokens, backend.configureSubscription(gid, autoUpdate = enabled, autoUpdateDelayMinutes = delayMin, fetchNow = false), outputs)
                        }
                        else -> jsonCmd(tokens, JSONObject().put("subscriptions", backend.subscriptionDiagnostics()), outputs)
                    }
                }
                "profiles" -> {
                    val gid = tokens.getOrNull(1)?.toLongOrNull()
                    val full = backend.profilesAndGroups()
                    if (gid != null) {
                        val arr = full.optJSONArray("profiles") ?: JSONArray()
                        val filtered = JSONArray()
                        for (i in 0 until arr.length()) {
                            val item = arr.optJSONObject(i) ?: continue
                            if (item.optLong("groupId", -1L) == gid) filtered.put(item)
                        }
                        full.put("profiles", filtered)
                    }
                    jsonCmd(tokens, full, outputs)
                }
                "profile" -> handleProfileCmd(backend, tokens.drop(1), outputs, tokens)
                "vpn" -> {
                    val act = tokens.getOrNull(1)?.lowercase() ?: error("Usage: vpn start|stop|reload|reset")
                    val mapped = if (act == "reset") "reset_connections" else act
                    require(mapped in setOf("start", "stop", "reload", "reset_connections")) { "Unsupported vpn action: $act" }
                    jsonCmd(tokens, backend.controlVpn(mapped), outputs)
                }
                "test" -> {
                    val pid = tokens.getOrNull(1)?.toLongOrNull()
                    jsonCmd(tokens, backend.runUrlTest(pid), outputs)
                }
                "diagnose" -> {
                    val pid = tokens.getOrNull(1)?.toLongOrNull()
                    jsonCmd(tokens, backend.runExtendedDiagnostics(pid), outputs)
                }
                "url" -> handleUrlCmd(backend, tokens.drop(1), outputs, tokens)
                "dns" -> {
                    val host = tokens.getOrNull(1) ?: error("Usage: dns <host>")
                    jsonCmd(tokens, backend.runDiagnosticSandbox(JSONObject().put("action", "dns_lookup").put("host", host)), outputs)
                }
                "tcpping" -> handleTcpPingCmd(backend, tokens.drop(1), outputs, tokens)
                "byedpi" -> handleByeDpiCmd(backend, tokens.drop(1), outputs, tokens)
                "quality" -> handleQualityCmd(backend, tokens.drop(1), outputs, tokens)
                "failover" -> handleFailoverCmd(backend, tokens.drop(1), outputs, tokens)
                "overlay" -> handleOverlayCmd(backend, tokens.drop(1), outputs, tokens)
                "settings" -> handleSettingsCmd(backend, tokens.drop(1), outputs, tokens)
                "telemetry" -> handleTelemetryCmd(backend, tokens.drop(1), outputs, tokens)
                "vps" -> handleExitVpsCmd(backend, tokens.drop(1), outputs, tokens)
                "ru" -> handleRuProtectionCmd(backend, tokens.drop(1), outputs, tokens)
                "direct" -> handleDirectDomainsCmd(backend, tokens.drop(1), outputs, tokens)
                "ui" -> handleUiCmd(backend, tokens.drop(1), outputs, tokens)
                "logs" -> {
                    val src = tokens.getOrNull(1) ?: "all"
                    val lines = tokens.getOrNull(2)?.toIntOrNull()?.coerceIn(1, 300) ?: 100
                    jsonCmd(tokens, JSONObject().put("logs", backend.recentLogs(lines, src)), outputs)
                }
                "events", "timeline" -> {
                    val limit = tokens.getOrNull(1)?.toIntOrNull()?.coerceIn(1, 300) ?: 80
                    val sinceMs = tokens.getOrNull(2)?.toLongOrNull() ?: 0L
                    val filter = tokens.getOrNull(3)
                    val events = if (cmd.lowercase() == "timeline" || (sinceMs == 0L && filter == null)) {
                        val arr = backend.recentLogs(limit, "events")
                        JSONObject().put("events", arr)
                    } else {
                        JSONObject().put("events", DiagnosticTimeline.toJsonArraySince(sinceMs, limit, filter))
                    }
                    jsonCmd(tokens, events, outputs)
                }
                "env" -> jsonCmd(tokens, backend.runDiagnosticSandbox(JSONObject().put("action", "runtime_env")), outputs)
                "ipcheck" -> {
                    val req = JSONObject().put("action", "ip_leak_check")
                    val argsList = tokens.drop(1)
                    if (argsList.contains("--ru")) req.put("include_ru_probe", true)
                    argsList.firstOrNull { !it.startsWith("--") }?.let { req.put("url", it) }
                    jsonCmd(tokens, backend.runDiagnosticSandbox(req), outputs)
                }
                "config" -> {
                    val pid = tokens.getOrNull(1)?.toLongOrNull() ?: error("Usage: config <profile_id> [--test]")
                    val forTest = tokens.contains("--test")
                    jsonCmd(
                        tokens,
                        backend.runDiagnosticSandbox(JSONObject().put("action", "inspect_built_config").put("profile_id", pid).put("for_test", forTest)),
                        outputs,
                    )
                }
                "matrix" -> {
                    val ids = tokens.drop(1).filter { it != "--speed" }.mapNotNull { it.toLongOrNull() }
                    val req = JSONObject().put("action", "protocol_matrix_benchmark").put("measure_speed", tokens.contains("--speed"))
                    if (ids.isNotEmpty()) req.put("profile_ids", JSONArray(ids))
                    jsonCmd(tokens, backend.runDiagnosticSandbox(req), outputs)
                }
                "script" -> handleScriptCmd(backend, tokens.drop(1), vars, scriptStore, stopOnError, outputs, tokens)
                else -> error("Unknown command: $cmd (try 'help')")
            }
        } catch (t: Throwable) {
            val msg = DiagnosticLogRedactor.redactLine(t.message ?: t.javaClass.simpleName)
            outputs += "ERR [$cmd]: $msg"
            JSONObject().put("command", cmd).put("ok", false).put("error", msg)
        }
    }

    private fun handleProfileCmd(
        backend: DiagnosticMcpProtocol.Backend,
        args: List<String>,
        outputs: MutableList<String>,
        fullTokens: List<String>,
    ): JSONObject {
        val sub = args.firstOrNull()?.lowercase() ?: error("Usage: profile details|select|import|rename|delete|clear-errors ...")
        return when (sub) {
            "details" -> {
                val pid = args.getOrNull(1)?.toLongOrNull() ?: error("Usage: profile details <id>")
                jsonCmd(fullTokens, backend.getProfileDetails(pid), outputs)
            }
            "select" -> {
                val pid = args.getOrNull(1)?.toLongOrNull() ?: error("Usage: profile select <id> [--no-reload]")
                val reload = !args.contains("--no-reload")
                jsonCmd(fullTokens, backend.selectProfile(pid, reload), outputs)
            }
            "import" -> {
                val link = args.getOrNull(1) ?: error("Usage: profile import <link> [group_id]")
                val req = JSONObject().put("action", "import_link").put("link", link)
                args.getOrNull(2)?.toLongOrNull()?.let { req.put("group_id", it) }
                jsonCmd(fullTokens, backend.manageProfile("import_link", req), outputs)
            }
            "rename" -> {
                val pid = args.getOrNull(1)?.toLongOrNull() ?: error("Usage: profile rename <id> <name>")
                val name = args.drop(2).joinToString(" ").trim()
                require(name.isNotBlank()) { "New name required" }
                jsonCmd(fullTokens, backend.manageProfile("rename", JSONObject().put("profile_id", pid).put("name", name)), outputs)
            }
            "delete" -> {
                val pid = args.getOrNull(1)?.toLongOrNull() ?: error("Usage: profile delete <id>")
                jsonCmd(fullTokens, backend.manageProfile("delete", JSONObject().put("profile_id", pid)), outputs)
            }
            "clear-errors" -> {
                val req = JSONObject().put("action", "clear_errors")
                args.getOrNull(1)?.toLongOrNull()?.let { req.put("profile_id", it) }
                jsonCmd(fullTokens, backend.manageProfile("clear_errors", req), outputs)
            }
            else -> error("Unknown profile subcommand: $sub")
        }
    }

    private fun handleUrlCmd(
        backend: DiagnosticMcpProtocol.Backend,
        args: List<String>,
        outputs: MutableList<String>,
        fullTokens: List<String>,
    ): JSONObject {
        val req = JSONObject().put("action", "url_probe")
        var i = 0
        while (i < args.size) {
            when (val t = args[i]) {
                "--via" -> {
                    val v = args.getOrNull(++i) ?: error("--via requires value")
                    if (v.startsWith("socks:")) {
                        req.put("via", "socks_port").put("socks_port", v.substringAfter("socks:").toInt())
                    } else {
                        req.put("via", if (v == "active") "active_tunnel" else v)
                    }
                }
                "--profile" -> req.put("profile_id", args.getOrNull(++i)?.toLongOrNull() ?: error("--profile requires numeric id"))
                "--speed" -> req.put("measure_speed", true)
                "--timeout" -> req.put("timeout_ms", args.getOrNull(++i)?.toIntOrNull() ?: 4500)
                else -> if (!req.has("url")) req.put("url", t)
            }
            i++
        }
        return jsonCmd(fullTokens, backend.runDiagnosticSandbox(req), outputs)
    }

    private fun handleTcpPingCmd(
        backend: DiagnosticMcpProtocol.Backend,
        args: List<String>,
        outputs: MutableList<String>,
        fullTokens: List<String>,
    ): JSONObject {
        val req = JSONObject().put("action", "tcp_tls_probe")
        val positional = mutableListOf<String>()
        var i = 0
        while (i < args.size) {
            when (args[i]) {
                "--tls" -> req.put("tls", true)
                "--no-tls" -> req.put("tls", false)
                "--sni" -> req.put("sni", args.getOrNull(++i) ?: error("--sni requires value"))
                "--alpn" -> req.put("alpn", args.getOrNull(++i) ?: error("--alpn requires value"))
                "--socks" -> req.put("via_socks_port", args.getOrNull(++i)?.toIntOrNull() ?: error("--socks requires port"))
                else -> positional += args[i]
            }
            i++
        }
        val host = positional.getOrNull(0) ?: error("Usage: tcpping <host> [port] [--tls] [--sni ...]")
        req.put("host", host)
        positional.getOrNull(1)?.toIntOrNull()?.let { req.put("port", it) }
        return jsonCmd(fullTokens, backend.runDiagnosticSandbox(req), outputs)
    }

    private fun handleByeDpiCmd(
        backend: DiagnosticMcpProtocol.Backend,
        args: List<String>,
        outputs: MutableList<String>,
        fullTokens: List<String>,
    ): JSONObject {
        val sub = args.firstOrNull()?.lowercase() ?: "status"
        return when (sub) {
            "status" -> jsonCmd(fullTokens, backend.getByeDpiStatus(), outputs)
            "set" -> {
                val pid = args.getOrNull(1)?.toLongOrNull() ?: error("Usage: byedpi set <profile_id> <mode> [--no-reload]")
                val mode = args.getOrNull(2) ?: error("Usage: byedpi set <profile_id> <mode>")
                jsonCmd(fullTokens, backend.configureProfileByeDpi(pid, mode, !args.contains("--no-reload")), outputs)
            }
            "standalone" -> {
                val preset = args.drop(1).firstOrNull { !it.startsWith("--") }
                val connect = args.contains("--connect")
                jsonCmd(fullTokens, backend.createByeDpiStandalone(null, preset, select = true, connect = connect), outputs)
            }
            "tune" -> {
                val target = args.getOrNull(1)
                val quick = !args.contains("--full")
                val res = if (target != null && target.startsWith("group:")) {
                    backend.tuneByeDpiProfile(null, target.substringAfter("group:").toLong(), quick)
                } else {
                    backend.tuneByeDpiProfile(target?.toLongOrNull(), null, quick)
                }
                jsonCmd(fullTokens, res, outputs)
            }
            "probe" -> {
                val req = JSONObject().put("action", "byedpi_probe")
                val urls = mutableListOf<String>()
                var i = 1
                while (i < args.size) {
                    when (args[i]) {
                        "--preset" -> req.put("preset_id", args.getOrNull(++i) ?: error("--preset requires id"))
                        "--args" -> {
                            val raw = args.getOrNull(++i) ?: error("--args requires string")
                            req.put("args", JSONArray(tokenize(raw)))
                        }
                        else -> urls += args[i]
                    }
                    i++
                }
                if (urls.isNotEmpty()) req.put("urls", JSONArray(urls))
                jsonCmd(fullTokens, backend.runDiagnosticSandbox(req), outputs)
            }
            else -> error("Unknown byedpi subcommand: $sub")
        }
    }

    private fun handleQualityCmd(
        backend: DiagnosticMcpProtocol.Backend,
        args: List<String>,
        outputs: MutableList<String>,
        fullTokens: List<String>,
    ): JSONObject {
        val target = args.firstOrNull { it != "check" && !it.startsWith("--") }
        val measureSpeed = !args.contains("--no-speed")
        val gid = if (target != null && target.startsWith("group:")) target.substringAfter("group:").toLongOrNull() else null
        val pid = if (target != null && !target.startsWith("group:")) target.toLongOrNull() else null
        return jsonCmd(fullTokens, backend.runGroupQualityCheck(gid, pid, measureSpeed), outputs)
    }

    private fun handleFailoverCmd(
        backend: DiagnosticMcpProtocol.Backend,
        args: List<String>,
        outputs: MutableList<String>,
        fullTokens: List<String>,
    ): JSONObject {
        return when (val sub = args.firstOrNull()?.lowercase() ?: "status") {
            "status" -> jsonCmd(fullTokens, backend.configureAutoFailover(null, null, false, null, false), outputs)
            "enable" -> jsonCmd(fullTokens, backend.configureAutoFailover(true, null, false, null, false), outputs)
            "disable" -> jsonCmd(fullTokens, backend.configureAutoFailover(false, null, false, null, false), outputs)
            "smart" -> {
                val on = args.getOrNull(1)?.lowercase() in setOf("1", "true", "on")
                jsonCmd(fullTokens, backend.configureAutoFailover(null, null, false, on, on), outputs)
            }
            "rerank" -> jsonCmd(fullTokens, backend.configureAutoFailover(null, null, false, null, true), outputs)
            "best", "recommended" -> jsonCmd(fullTokens, backend.configureAutoFailover(true, null, true, true, true), outputs)
            "order" -> {
                val ids = args.drop(1).mapNotNull { it.toLongOrNull() }
                require(ids.isNotEmpty()) { "Usage: failover order <id1> <id2> ..." }
                jsonCmd(fullTokens, backend.configureAutoFailover(null, ids, false, null, false), outputs)
            }
            else -> error("Unknown failover subcommand: $sub")
        }
    }

    private fun handleOverlayCmd(
        backend: DiagnosticMcpProtocol.Backend,
        args: List<String>,
        outputs: MutableList<String>,
        fullTokens: List<String>,
    ): JSONObject {
        val testBanner = args.contains("--test")
        var mode: String? = null
        var duration: Int? = null
        args.filter { it != "--test" }.forEach { tok ->
            when {
                tok.toIntOrNull() != null -> duration = tok.toInt()
                tok == "alerts" -> mode = "alerts_only"
                tok in setOf("off", "alerts_only", "all") -> mode = tok
            }
        }
        return jsonCmd(fullTokens, backend.configureTvOverlay(mode, testBanner, duration), outputs)
    }

    private fun handleSettingsCmd(
        backend: DiagnosticMcpProtocol.Backend,
        args: List<String>,
        outputs: MutableList<String>,
        fullTokens: List<String>,
    ): JSONObject {
        if (args.isEmpty() || args[0].lowercase() == "get") {
            return jsonCmd(fullTokens, backend.appStatus().optJSONObject("settings") ?: JSONObject(), outputs)
        }
        val req = JSONObject()
        args.dropWhile { it.lowercase() == "set" }.forEach { tok ->
            if (tok == "--reload") {
                req.put("reload", true)
            } else if ('=' in tok) {
                val (k, v) = tok.split('=', limit = 2)
                when {
                    v.equals("true", true) -> req.put(k, true)
                    v.equals("false", true) -> req.put(k, false)
                    v.toIntOrNull() != null -> req.put(k, v.toInt())
                    else -> req.put(k, v)
                }
            }
        }
        return jsonCmd(fullTokens, backend.updateRuntimeSettings(req), outputs)
    }

    private fun handleTelemetryCmd(
        backend: DiagnosticMcpProtocol.Backend,
        args: List<String>,
        outputs: MutableList<String>,
        fullTokens: List<String>,
    ): JSONObject {
        return when (val sub = args.firstOrNull()?.lowercase() ?: "summary") {
            "summary", "apps", "events" -> jsonCmd(fullTokens, backend.appTelemetry(sub), outputs)
            "clear" -> jsonCmd(fullTokens, backend.appTelemetry("clear"), outputs)
            "exclude" -> {
                val pkg = args.getOrNull(1) ?: error("Usage: telemetry exclude <package>")
                jsonCmd(fullTokens, backend.appTelemetry("exclude", JSONObject().put("package", pkg)), outputs)
            }
            "include" -> {
                val pkg = args.getOrNull(1) ?: error("Usage: telemetry include <package>")
                jsonCmd(fullTokens, backend.appTelemetry("include", JSONObject().put("package", pkg)), outputs)
            }
            else -> error("Usage: telemetry [summary|apps|events|clear|exclude <pkg>|include <pkg>]")
        }
    }

    private fun handleExitVpsCmd(
        backend: DiagnosticMcpProtocol.Backend,
        args: List<String>,
        outputs: MutableList<String>,
        fullTokens: List<String>,
    ): JSONObject {
        return when (val sub = args.firstOrNull()?.lowercase() ?: "status") {
            "status" -> {
                val settings = backend.appStatus().optJSONObject("settings") ?: JSONObject()
                jsonCmd(
                    fullTokens,
                    JSONObject()
                        .put("globalExitProxyEnabled", settings.optBoolean("globalExitProxyEnabled", false))
                        .put("globalExitProxyId", settings.optLong("globalExitProxyId", 0L)),
                    outputs,
                )
            }
            "on", "off" -> jsonCmd(
                fullTokens,
                backend.updateRuntimeSettings(JSONObject().put("global_exit_proxy_enabled", sub == "on").put("reload", true)),
                outputs,
            )
            "set" -> {
                val pid = args.getOrNull(1)?.toLongOrNull() ?: error("Usage: vps set <profile_id>")
                jsonCmd(
                    fullTokens,
                    backend.updateRuntimeSettings(
                        JSONObject()
                            .put("global_exit_proxy_id", pid)
                            .put("global_exit_proxy_enabled", true)
                            .put("reload", true),
                    ),
                    outputs,
                )
            }
            else -> error("Usage: vps [status|on|off|set <profile_id>]")
        }
    }

    private fun handleRuProtectionCmd(
        backend: DiagnosticMcpProtocol.Backend,
        args: List<String>,
        outputs: MutableList<String>,
        fullTokens: List<String>,
    ): JSONObject {
        return when (val sub = args.firstOrNull()?.lowercase() ?: "status") {
            "status" -> {
                val settings = backend.appStatus().optJSONObject("settings") ?: JSONObject()
                jsonCmd(
                    fullTokens,
                    JSONObject().put("ruProtection", settings.optBoolean("ruProtection", true)),
                    outputs,
                )
            }
            "on", "off" -> jsonCmd(
                fullTokens,
                backend.updateRuntimeSettings(JSONObject().put("ru_protection", sub == "on").put("reload", true)),
                outputs,
            )
            else -> error("Usage: ru [status|on|off]")
        }
    }

    private fun handleDirectDomainsCmd(
        backend: DiagnosticMcpProtocol.Backend,
        args: List<String>,
        outputs: MutableList<String>,
        fullTokens: List<String>,
    ): JSONObject {
        var reload = true
        var ruleName: String? = null
        val packages = mutableListOf<String>()
        val positional = mutableListOf<String>()
        var i = 0
        while (i < args.size) {
            when (args[i]) {
                "--no-reload" -> reload = false
                "--pkg" -> {
                    val pkg = args.getOrNull(i + 1) ?: error("Missing value for --pkg")
                    packages += pkg
                    i++
                }
                "--rule" -> {
                    ruleName = args.getOrNull(i + 1) ?: error("Missing value for --rule")
                    i++
                }
                else -> positional += args[i]
            }
            i++
        }
        val sub = positional.firstOrNull()?.lowercase() ?: "list"
        val domains = positional.drop(1)
        val payload = JSONObject()
            .put("action", sub)
            .put("domains", JSONArray(domains))
            .put("reload", reload)
        if (packages.isNotEmpty()) payload.put("packages", JSONArray(packages))
        if (!ruleName.isNullOrBlank()) payload.put("rule_name", ruleName)
        return jsonCmd(fullTokens, backend.configureDirectDomains(payload), outputs)
    }

    private fun handleUiCmd(
        backend: DiagnosticMcpProtocol.Backend,
        args: List<String>,
        outputs: MutableList<String>,
        fullTokens: List<String>,
    ): JSONObject {
        return when (val sub = args.firstOrNull()?.lowercase() ?: "state") {
            "state" -> jsonCmd(fullTokens, backend.getUiState(), outputs)
            "screenshot" -> {
                val shot = backend.captureUiScreenshot()
                if (shot.has("_mcp_image_base64")) {
                    shot.put("_mcp_image_base64", "<omitted-base64:${shot.optString("_mcp_image_base64").length}ch>")
                }
                jsonCmd(fullTokens, shot, outputs)
            }
            "action" -> {
                val act = args.getOrNull(1) ?: error("Usage: ui action <name> [arg] [index]")
                val arg = args.getOrNull(2)
                val idx = args.getOrNull(3)?.toIntOrNull() ?: 0
                jsonCmd(fullTokens, backend.performUiAction(act, arg, idx), outputs)
            }
            else -> error("Unknown ui subcommand: $sub")
        }
    }

    private fun handleScriptCmd(
        backend: DiagnosticMcpProtocol.Backend,
        args: List<String>,
        vars: MutableMap<String, String>,
        scriptStore: ScriptStore,
        stopOnError: Boolean,
        outputs: MutableList<String>,
        fullTokens: List<String>,
    ): JSONObject {
        val sub = args.firstOrNull()?.lowercase() ?: "list"
        return when (sub) {
            "list" -> jsonCmd(fullTokens, JSONObject().put("scripts", JSONArray(scriptStore.listNames())), outputs)
            "show" -> {
                val name = args.getOrNull(1) ?: error("Usage: script show <name>")
                val body = scriptStore.get(name) ?: error("Script not found: $name")
                outputs += body
                JSONObject().put("command", "script show").put("ok", true).put("name", name).put("body", body)
            }
            "save" -> {
                val name = args.getOrNull(1) ?: error("Usage: script save <name> <body...>")
                require(name.matches(Regex("[A-Za-z0-9._-]{1,48}"))) { "Invalid script name" }
                val body = args.drop(2).joinToString(" ").replace("\\n", "\n")
                require(body.isNotBlank()) { "Script body required" }
                scriptStore.save(name, body)
                jsonCmd(fullTokens, JSONObject().put("saved", name).put("bytes", body.length), outputs)
            }
            "delete" -> {
                val name = args.getOrNull(1) ?: error("Usage: script delete <name>")
                jsonCmd(fullTokens, JSONObject().put("deleted", scriptStore.delete(name)).put("name", name), outputs)
            }
            "run" -> {
                val name = args.getOrNull(1) ?: error("Usage: script run <name>")
                val body = scriptStore.get(name) ?: error("Script not found: $name")
                val envObj = JSONObject()
                vars.forEach { (k, v) -> envObj.put(k, v) }
                val nested = execute(backend, JSONObject().put("script", body).put("stop_on_error", stopOnError).put("env", envObj), scriptStore)
                outputs += nested.optString("output")
                nested
            }
            else -> error("Unknown script subcommand: $sub")
        }
    }

    private fun jsonCmd(tokens: List<String>, payload: JSONObject, outputs: MutableList<String>): JSONObject {
        val hasErr = payload.has("error") && !payload.optBoolean("accepted", true)
        outputs += payload.toString(2)
        return JSONObject()
            .put("command", tokens.firstOrNull().orEmpty())
            .put("ok", !hasErr)
            .put("data", payload)
    }

    private fun okLine(tokens: List<String>, payload: JSONObject, outputs: MutableList<String>, text: String?): JSONObject {
        if (!text.isNullOrBlank()) outputs += text
        return JSONObject().put("command", tokens.firstOrNull().orEmpty()).put("ok", true).put("data", payload)
    }

    private fun buildHelpText(): String = """
        TunXBox CLI Commands:
          status | conn | diagnostics [id] | subscriptions | env
          profiles [gid] | profile details|select|import|rename|delete|clear-errors ...
          vpn start|stop|reload|reset
          test [id] | diagnose [id] | config <id> [--test] | matrix [ids...] [--speed]
          url <url> [--via direct|active|socks:<port>] [--profile <id>] [--speed]
          dns <host> | tcpping <host> [port] [--tls] [--sni <sni>] [--alpn <alpn>] [--socks <port>]
          byedpi status | byedpi set <id> <mode> | byedpi standalone [preset] [--connect]
          byedpi tune [id|group:gid] [--full] | byedpi probe [--preset id|--args "..."] [urls...]
          quality check [id|group:gid] [--no-speed]
          failover status|enable|disable|smart <on|off>|rerank|order <ids...>
          overlay <off|alerts|all> [duration_s] [--test]
          settings get | settings set <k=v...> [--reload]
          telemetry [summary|clear|exclude <pkg>|include <pkg>] | ru [on|off] | direct [list|add <d...>|remove <d...>|set <d...>|clear] [--pkg <pkg>] [--rule <name>] | vps [status|on|off|set <id>] | ipcheck [url] [--ru]
          ui state|screenshot|action <name> [arg] [idx]
          logs [all|core|neko|logcat|timeline|events|byedpi] [lines]
          events [lines] [since_ms] [filter]
          set KEY=VAL | echo <text> | sleep <ms> | repeat <N> <cmd...>
          script list|show|save|run|delete ...
    """.trimIndent()
}
