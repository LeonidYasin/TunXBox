package io.nekohasekai.sagernet.ui.diagnostics

import com.google.gson.Gson
import com.google.gson.GsonBuilder

/**
 * Pure JVM builder for TunXBox MCP client configurations (clipboard JSON & compact QR payloads).
 */
object DiagnosticMcpConfigHelper {
    private val compactGson: Gson = GsonBuilder().disableHtmlEscaping().create()
    private val prettyGson: Gson = GsonBuilder().disableHtmlEscaping().setPrettyPrinting().create()

    fun selectPrimaryBaseUrl(
        lanUrls: List<String>,
        fallbackPort: Int,
    ): String {
        return lanUrls.firstOrNull { !it.contains("127.0.0.1") }
            ?: lanUrls.firstOrNull()
            ?: "http://127.0.0.1:$fallbackPort"
    }

    fun buildMcpConfigMap(
        baseUrl: String,
        token: String,
        serverName: String = "tunxbox",
    ): Map<String, Any> {
        val cleanBase = baseUrl.trim().trimEnd('/')
        val mcpUrl = if (cleanBase.endsWith("/mcp")) cleanBase else "$cleanBase/mcp"
        val server = linkedMapOf<String, Any>(
            "type" to "http",
            "url" to mcpUrl,
            "headers" to linkedMapOf("Authorization" to "Bearer $token"),
        )
        return linkedMapOf("mcpServers" to linkedMapOf(serverName to server))
    }

    fun buildPrettyMcpConfigJson(
        baseUrl: String,
        token: String,
        serverName: String = "tunxbox",
    ): String = prettyGson.toJson(buildMcpConfigMap(baseUrl, token, serverName))

    /**
     * Compact single-line JSON keeps QR version low so modules stay large on 720p/1080p TV screens.
     */
    fun buildCompactMcpConfigJson(
        baseUrl: String,
        token: String,
        serverName: String = "tunxbox",
    ): String = compactGson.toJson(buildMcpConfigMap(baseUrl, token, serverName))
}
