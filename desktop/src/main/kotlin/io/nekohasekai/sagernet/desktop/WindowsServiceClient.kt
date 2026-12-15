package io.nekohasekai.sagernet.desktop

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.File
import java.net.HttpURLConnection
import java.net.URI
import java.nio.charset.StandardCharsets

/**
 * Communicates with tunxbox-core daemon / TunXBoxService on localhost (default 127.0.0.1:8769)
 * using the persisted Bearer token file.
 */
class WindowsServiceClient(
    private val baseUrl: String = "http://127.0.0.1:8769",
    private val tokenFile: File = WindowsSystemNetwork.defaultDaemonTokenFile(),
) {
    fun isReachable(): Boolean = runCatching {
        val conn = (URI("$baseUrl/health").toURL().openConnection() as HttpURLConnection).apply {
            connectTimeout = 1200
            readTimeout = 1200
        }
        conn.responseCode == 200
    }.getOrDefault(false)

    private fun readToken(): String? = runCatching {
        if (tokenFile.isFile) tokenFile.readText(StandardCharsets.UTF_8).trim().takeIf { it.isNotEmpty() } else null
    }.getOrNull()

    fun checkConfig(configJson: String): Result<Unit> = postJson("/check", configJson)

    fun startConfig(configJson: String): Result<Unit> = postJson("/start", configJson)

    fun stop(): Result<Unit> = postJson("/stop", "{}")

    fun statusJson(): JsonObject? = getJson("/status")?.takeIf { it.isJsonObject }?.asJsonObject

    fun logs(): List<String> {
        val arr = getJson("/logs")?.takeIf { it.isJsonArray }?.asJsonArray ?: return emptyList()
        return arr.mapNotNull { el ->
            val obj = el.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapNotNull null
            obj.get("message")?.asString
        }
    }

    private fun postJson(path: String, body: String): Result<Unit> {
        val token = readToken()
            ?: return Result.failure(IllegalStateException("Daemon token not found at ${tokenFile.absolutePath}"))
        return runCatching {
            val conn = (URI("$baseUrl$path").toURL().openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 4000
                readTimeout = 10000
                setRequestProperty("Authorization", "Bearer $token")
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
            }
            conn.outputStream.use { it.write(body.toByteArray(StandardCharsets.UTF_8)) }
            val code = conn.responseCode
            val resp = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader(StandardCharsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (code !in 200..299) {
                val errMsg = runCatching { JsonParser.parseString(resp).asJsonObject.get("error")?.asString }.getOrNull()
                throw IllegalStateException(errMsg ?: "Daemon HTTP $code")
            }
        }
    }

    private fun getJson(path: String) = runCatching {
        val token = readToken() ?: return@runCatching null
        val conn = (URI("$baseUrl$path").toURL().openConnection() as HttpURLConnection).apply {
            connectTimeout = 2000
            readTimeout = 4000
            setRequestProperty("Authorization", "Bearer $token")
        }
        if (conn.responseCode != 200) return@runCatching null
        val txt = conn.inputStream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
        JsonParser.parseString(txt)
    }.getOrNull()
}
