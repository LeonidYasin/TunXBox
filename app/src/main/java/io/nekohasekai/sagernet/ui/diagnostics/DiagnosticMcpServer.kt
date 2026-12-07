package io.nekohasekai.sagernet.ui.diagnostics

import fi.iki.elonen.NanoHTTPD
import io.nekohasekai.sagernet.ktx.app
import io.nekohasekai.sagernet.ui.tv.TransferProtocol
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

/**
 * Local LAN/localhost HTTP + MCP server.
 * Probes preferredPort..(preferredPort+10) and falls back to an ephemeral port if occupied.
 * Access is restricted to loopback and private LAN peers with Bearer token authentication.
 */
class DiagnosticMcpServer private constructor(
    port: Int,
    private val expectedToken: String,
    private val backend: DiagnosticMcpProtocol.Backend
) : NanoHTTPD("0.0.0.0", port) {

    private val requestCounter = AtomicInteger(0)
    val requestCount: Int get() = requestCounter.get()
    val boundPort: Int get() = listeningPort

    init {
        start(60_000, true)
    }

    override fun serve(session: IHTTPSession): Response {
        return try {
            serveInternal(session)
        } catch (t: Throwable) {
            jsonResponse(
                500,
                JSONObject().put("error", DiagnosticLogRedactor.redactLine(t.message ?: t.javaClass.simpleName)).toString()
            )
        }
    }

    private fun serveInternal(session: IHTTPSession): Response {
        requestCounter.incrementAndGet()
        if (session.headers["transfer-encoding"] != null) {
            return jsonResponse(400, JSONObject().put("error", "Chunked transfer-encoding not supported").toString())
        }
        val methodName = session.method.name
        var bodyText: String? = null
        if (methodName == "POST") {
            val length = session.headers["content-length"]?.toLongOrNull()
                ?: return jsonResponse(400, JSONObject().put("error", "Content-Length required").toString())
            if (length < 0 || length > DiagnosticMcpProtocol.MAX_BODY_BYTES) {
                return jsonResponse(413, JSONObject().put("error", "Request body too large").toString())
            }
            if (length > 0) {
                bodyText = try {
                    String(TransferProtocol.readBody(session.inputStream, length.toInt()), Charsets.UTF_8)
                } catch (_: Exception) {
                    return jsonResponse(400, JSONObject().put("error", "Failed to read request body").toString())
                }
            }
        }
        val queryMap = session.parms ?: emptyMap()
        val result = DiagnosticMcpProtocol.handle(
            method = methodName,
            uri = session.uri,
            query = queryMap,
            headers = session.headers,
            remoteIp = session.remoteIpAddress,
            expectedPort = listeningPort,
            expectedToken = expectedToken,
            body = bodyText,
            backend = backend,
            dashboardHtml = ::loadHtml
        )
        return buildResponse(result)
    }

    private fun loadHtml(): String = runCatching {
        app.assets.open("diagnostic-mcp.html").bufferedReader().use { it.readText() }
    }.getOrDefault("<html><body><h3>TunXBox Diagnostics API</h3><p>Use POST /mcp or GET /api/v1/status with Bearer token.</p></body></html>")

    private fun buildResponse(data: DiagnosticMcpProtocol.HttpResponseData): Response {
        val status = Response.Status.lookup(data.status) ?: Response.Status.INTERNAL_ERROR
        return newFixedLengthResponse(status, data.contentType, data.body).apply {
            addHeader("Cache-Control", "no-store")
            addHeader("Referrer-Policy", "no-referrer")
            addHeader("X-Content-Type-Options", "nosniff")
            if (data.contentType.startsWith("text/html")) {
                addHeader("X-Frame-Options", "DENY")
                addHeader(
                    "Content-Security-Policy",
                    "default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; connect-src 'self'; frame-ancestors 'none'; base-uri 'none'; form-action 'none'"
                )
            }
        }
    }

    private fun jsonResponse(statusCode: Int, json: String): Response =
        buildResponse(DiagnosticMcpProtocol.HttpResponseData(statusCode, "application/json; charset=utf-8", json))

    companion object {
        fun startWithPortFallback(
            preferredPort: Int,
            token: String,
            backend: DiagnosticMcpProtocol.Backend
        ): DiagnosticMcpServer {
            val candidates = (preferredPort..(preferredPort + 10).coerceAtMost(65535)).toList() + 0
            var lastError: IOException? = null
            for (port in candidates) {
                try {
                    return DiagnosticMcpServer(port, token, backend)
                } catch (e: IOException) {
                    lastError = e
                }
            }
            throw lastError ?: IOException("Unable to bind DiagnosticMcpServer")
        }
    }
}
