package io.nekohasekai.sagernet.desktop

import com.google.gson.GsonBuilder
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.File
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.UUID

data class DesktopProfile(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val type: String,
    val server: String,
    val serverPort: Int,
    val rawUri: String = "",
    val outboundJson: String = "",
)

data class DesktopState(
    val selectedProfileId: String? = null,
    val exitVpsEnabled: Boolean = false,
    val exitVpsProfileId: String? = null,
    val ruProtection: Boolean = true,
    val networkMode: WindowsNetworkMode = WindowsNetworkMode.SYSTEM_PROXY,
    val mixedPort: Int = 2080,
    val byeDpiEnabled: Boolean = false,
    val byeDpiPort: Int = 10809,
    val byeDpiArgs: String = "-Ku -a1 -An -o1 -s5 -r1+s -d1",
    val language: String = "ru",
    val profiles: List<DesktopProfile> = emptyList(),
)

/**
 * Lightweight persisted profile/settings repository + URI/JSON parser for TunXBox Desktop (W1).
 */
class DesktopProfileStore(
    private val stateFile: File = defaultStateFile(),
) {
    private val gson = GsonBuilder().setPrettyPrinting().create()

    @Synchronized
    fun load(): DesktopState {
        if (!stateFile.isFile) return DesktopState()
        return runCatching {
            gson.fromJson(stateFile.readText(StandardCharsets.UTF_8), DesktopState::class.java) ?: DesktopState()
        }.getOrDefault(DesktopState())
    }

    @Synchronized
    fun save(state: DesktopState) {
        stateFile.parentFile?.mkdirs()
        stateFile.writeText(gson.toJson(state), StandardCharsets.UTF_8)
    }

    fun selectedProfile(state: DesktopState = load()): DesktopProfile? =
        state.profiles.firstOrNull { it.id == state.selectedProfileId } ?: state.profiles.firstOrNull()

    fun exitVpsProfile(state: DesktopState = load()): DesktopProfile? =
        if (state.exitVpsEnabled) state.profiles.firstOrNull { it.id == state.exitVpsProfileId } else null

    companion object {
        fun defaultDataDir(): File {
            val os = System.getProperty("os.name").orEmpty().lowercase()
            return if ("win" in os) {
                val appData = System.getenv("APPDATA")?.takeIf { it.isNotBlank() } ?: System.getProperty("user.home")
                File(appData, "TunXBox")
            } else {
                File(System.getProperty("user.home"), ".config/tunxbox")
            }
        }

        fun defaultStateFile(): File = File(defaultDataDir(), "desktop-state.json")

        fun parseLinkOrJson(rawInput: String): List<DesktopProfile> {
            val text = rawInput.trim()
            if (text.isEmpty()) return emptyList()
            if (text.startsWith("{") || text.startsWith("[")) {
                return parseSingBoxJson(text)
            }
            return text.lines()
                .map { it.trim() }
                .filter { it.isNotEmpty() && !it.startsWith("#") }
                .mapNotNull { parseSingleUri(it) }
        }

        private fun parseSingBoxJson(text: String): List<DesktopProfile> {
            val el = JsonParser.parseString(text)
            val candidates = mutableListOf<JsonObject>()
            if (el.isJsonObject) {
                val obj = el.asJsonObject
                if (obj.has("outbounds") && obj.get("outbounds").isJsonArray) {
                    obj.getAsJsonArray("outbounds").mapNotNullTo(candidates) { it.takeIf(JsonElement::isJsonObject)?.asJsonObject }
                } else {
                    candidates += obj
                }
            } else if (el.isJsonArray) {
                el.asJsonArray.mapNotNullTo(candidates) { it.takeIf(JsonElement::isJsonObject)?.asJsonObject }
            }
            return candidates.mapNotNull { obj ->
                val type = obj.get("type")?.asString ?: return@mapNotNull null
                if (type in setOf("direct", "block", "dns", "selector", "urltest")) return@mapNotNull null
                val server = obj.get("server")?.asString.orEmpty()
                val port = obj.get("server_port")?.asInt ?: 0
                if (server.isBlank() || port <= 0) return@mapNotNull null
                val name = obj.get("tag")?.asString?.takeIf { it.isNotBlank() } ?: "$type ($server:$port)"
                DesktopProfile(
                    name = name,
                    type = type,
                    server = server,
                    serverPort = port,
                    outboundJson = obj.toString(),
                )
            }
        }

        private fun parseSingleUri(line: String): DesktopProfile? {
            return when {
                line.startsWith("ss://", ignoreCase = true) -> parseShadowsocks(line)
                line.startsWith("vless://", ignoreCase = true) -> parseVless(line)
                line.startsWith("trojan://", ignoreCase = true) -> parseTrojan(line)
                line.startsWith("socks://", ignoreCase = true) ||
                    line.startsWith("socks5://", ignoreCase = true) -> parseSocksOrHttp(line, "socks")
                line.startsWith("http://", ignoreCase = true) ||
                    line.startsWith("https://", ignoreCase = true) -> parseSocksOrHttp(line, "http")
                else -> null
            }
        }

        private fun parseShadowsocks(uri: String): DesktopProfile? {
            val withoutScheme = uri.substring(5)
            val hashIdx = withoutScheme.indexOf('#')
            val remark = if (hashIdx >= 0) urlDecode(withoutScheme.substring(hashIdx + 1)) else ""
            val main = if (hashIdx >= 0) withoutScheme.substring(0, hashIdx) else withoutScheme
            val queryIdx = main.indexOf('?')
            val authHost = if (queryIdx >= 0) main.substring(0, queryIdx) else main

            val (method, password, host, port) = if ('@' in authHost) {
                val (userPart, hostPort) = authHost.split('@', limit = 2)
                val decodedUser = if (':' in userPart) userPart else decodeBase64Flexible(userPart)
                val creds = decodedUser.split(':', limit = 2)
                if (creds.size != 2) return null
                val (h, p) = splitHostPort(hostPort) ?: return null
                Quad(urlDecode(creds[0]), urlDecode(creds[1]), h, p)
            } else {
                val decoded = decodeBase64Flexible(authHost)
                val at = decoded.lastIndexOf('@')
                if (at <= 0) return null
                val creds = decoded.substring(0, at).split(':', limit = 2)
                val (h, p) = splitHostPort(decoded.substring(at + 1)) ?: return null
                if (creds.size != 2) return null
                Quad(creds[0], creds[1], h, p)
            }

            val obj = JsonObject().apply {
                addProperty("type", "shadowsocks")
                addProperty("server", host)
                addProperty("server_port", port)
                addProperty("method", method)
                addProperty("password", password)
            }
            return DesktopProfile(
                name = remark.ifBlank { "SS $host:$port" },
                type = "shadowsocks",
                server = host,
                serverPort = port,
                rawUri = uri,
                outboundJson = obj.toString(),
            )
        }

        private fun parseVless(rawUri: String): DesktopProfile? {
            val uri = URI(rawUri)
            val uuid = uri.userInfo ?: return null
            val host = uri.host ?: return null
            val port = if (uri.port > 0) uri.port else 443
            val params = parseQuery(uri.rawQuery)
            val remark = uri.fragment?.let(::urlDecode).orEmpty()

            val obj = JsonObject().apply {
                addProperty("type", "vless")
                addProperty("server", host)
                addProperty("server_port", port)
                addProperty("uuid", uuid)
                params["flow"]?.takeIf { it.isNotBlank() }?.let { addProperty("flow", it) }

                val security = params["security"].orEmpty().lowercase()
                if (security == "tls" || security == "reality") {
                    add("tls", JsonObject().apply {
                        addProperty("enabled", true)
                        params["sni"]?.takeIf { it.isNotBlank() }?.let { addProperty("server_name", it) }
                        if (params["allowInsecure"] == "1") addProperty("insecure", true)
                        params["fp"]?.takeIf { it.isNotBlank() }?.let { fp ->
                            add("utls", JsonObject().apply {
                                addProperty("enabled", true)
                                addProperty("fingerprint", fp)
                            })
                        }
                        if (security == "reality") {
                            add("reality", JsonObject().apply {
                                addProperty("enabled", true)
                                params["pbk"]?.let { addProperty("public_key", it) }
                                params["sid"]?.let { addProperty("short_id", it) }
                            })
                        }
                    })
                }
                val netType = params["type"]?.lowercase().orEmpty()
                when (netType) {
                    "ws" -> add("transport", JsonObject().apply {
                        addProperty("type", "ws")
                        params["path"]?.let { addProperty("path", urlDecode(it)) }
                        params["host"]?.takeIf { it.isNotBlank() }?.let { h ->
                            add("headers", JsonObject().apply { addProperty("Host", h) })
                        }
                    })
                    "grpc" -> add("transport", JsonObject().apply {
                        addProperty("type", "grpc")
                        params["serviceName"]?.let { addProperty("service_name", it) }
                    })
                }
            }
            return DesktopProfile(
                name = remark.ifBlank { "VLESS $host:$port" },
                type = "vless",
                server = host,
                serverPort = port,
                rawUri = rawUri,
                outboundJson = obj.toString(),
            )
        }

        private fun parseTrojan(rawUri: String): DesktopProfile? {
            val uri = URI(rawUri)
            val password = uri.userInfo ?: return null
            val host = uri.host ?: return null
            val port = if (uri.port > 0) uri.port else 443
            val params = parseQuery(uri.rawQuery)
            val remark = uri.fragment?.let(::urlDecode).orEmpty()
            val obj = JsonObject().apply {
                addProperty("type", "trojan")
                addProperty("server", host)
                addProperty("server_port", port)
                addProperty("password", password)
                add("tls", JsonObject().apply {
                    addProperty("enabled", true)
                    (params["sni"] ?: host).takeIf { it.isNotBlank() }?.let { addProperty("server_name", it) }
                    if (params["allowInsecure"] == "1") addProperty("insecure", true)
                })
            }
            return DesktopProfile(
                name = remark.ifBlank { "Trojan $host:$port" },
                type = "trojan",
                server = host,
                serverPort = port,
                rawUri = rawUri,
                outboundJson = obj.toString(),
            )
        }

        private fun parseSocksOrHttp(rawUri: String, type: String): DesktopProfile? {
            val uri = URI(rawUri)
            val host = uri.host ?: return null
            val port = if (uri.port > 0) uri.port else if (type == "http") 80 else 1080
            val remark = uri.fragment?.let(::urlDecode).orEmpty()
            val obj = JsonObject().apply {
                addProperty("type", type)
                addProperty("server", host)
                addProperty("server_port", port)
                val userInfo = uri.userInfo
                if (!userInfo.isNullOrBlank()) {
                    val parts = userInfo.split(':', limit = 2)
                    addProperty("username", parts[0])
                    if (parts.size == 2) addProperty("password", parts[1])
                }
            }
            return DesktopProfile(
                name = remark.ifBlank { "${type.uppercase()} $host:$port" },
                type = type,
                server = host,
                serverPort = port,
                rawUri = rawUri,
                outboundJson = obj.toString(),
            )
        }

        private data class Quad(val a: String, val b: String, val c: String, val d: Int)

        private fun splitHostPort(hp: String): Pair<String, Int>? {
            return if (hp.startsWith("[")) {
                val close = hp.indexOf(']')
                if (close < 0) return null
                val host = hp.substring(1, close)
                val port = hp.substring(close + 1).removePrefix(":").toIntOrNull() ?: return null
                host to port
            } else {
                val colon = hp.lastIndexOf(':')
                if (colon <= 0) return null
                val host = hp.substring(0, colon)
                val port = hp.substring(colon + 1).toIntOrNull() ?: return null
                host to port
            }
        }

        private fun decodeBase64Flexible(raw: String): String {
            val cleaned = raw.trim().replace('-', '+').replace('_', '/')
            val padded = when (cleaned.length % 4) {
                2 -> "$cleaned=="
                3 -> "$cleaned="
                else -> cleaned
            }
            return String(Base64.getDecoder().decode(padded), StandardCharsets.UTF_8)
        }

        private fun parseQuery(query: String?): Map<String, String> {
            if (query.isNullOrBlank()) return emptyMap()
            return query.split('&').mapNotNull { kv ->
                val idx = kv.indexOf('=')
                if (idx <= 0) null else urlDecode(kv.substring(0, idx)) to urlDecode(kv.substring(idx + 1))
            }.toMap()
        }

        private fun urlDecode(s: String): String =
            runCatching { URLDecoder.decode(s, StandardCharsets.UTF_8.name()) }.getOrDefault(s)
    }
}
