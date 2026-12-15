package io.nekohasekai.sagernet.desktop

import com.google.gson.JsonObject
import fi.iki.elonen.NanoHTTPD
import java.io.File

private class DesktopStatusServer(port: Int, private val sampleConfigJson: String) : NanoHTTPD("127.0.0.1", port) {
    override fun serve(session: IHTTPSession): Response {
        val payload = JsonObject().apply {
            addProperty("app", "TunXBox Desktop")
            addProperty("status", "scaffold_ready")
            addProperty("configLength", sampleConfigJson.length)
        }.toString()
        return newFixedLengthResponse(Response.Status.OK, "application/json", payload)
    }
}

fun main(args: Array<String>) {
    val sampleJson = WindowsRuPolicy.buildConfigJson(WindowsProfileOptions())
    when (args.firstOrNull()) {
        "--print-sample-config" -> println(sampleJson)
        "--check" -> {
            val path = args.getOrNull(1) ?: "config.json"
            val (code, out) = WindowsCoreProcess().checkConfig(File(path))
            println(out)
            if (code != 0) kotlin.system.exitProcess(code)
        }
        "--serve" -> {
            val port = args.getOrNull(1)?.toIntOrNull() ?: 8768
            val srv = DesktopStatusServer(port, sampleJson)
            srv.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false)
            println("TunXBox Desktop preview server listening on http://127.0.0.1:$port")
            Thread.sleep(Long.MAX_VALUE)
        }
        else -> {
            println("TunXBox Desktop (Windows port scaffold)")
            println("Usage: --print-sample-config | --check <config.json> | --serve [port]")
        }
    }
}
