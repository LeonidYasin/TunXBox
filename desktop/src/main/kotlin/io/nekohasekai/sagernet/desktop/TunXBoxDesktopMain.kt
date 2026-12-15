package io.nekohasekai.sagernet.desktop

import fi.iki.elonen.NanoHTTPD
import java.io.File
import java.util.concurrent.CountDownLatch
import kotlin.system.exitProcess

fun main(args: Array<String>) {
    val sampleJson = WindowsRuPolicy.buildConfigJson(WindowsProfileOptions())
    when (args.firstOrNull()) {
        "--print-sample-config" -> println(sampleJson)
        "--check" -> {
            val path = args.getOrNull(1) ?: "config.json"
            val (code, out) = WindowsCoreProcess().checkConfig(File(path))
            println(out)
            if (code != 0) exitProcess(code)
        }
        "--serve", "--ui" -> {
            val port = args.getOrNull(1)?.toIntOrNull() ?: 8768
            val openBrowser = args.firstOrNull() == "--ui"
            val controller = DesktopController()
            val latch = CountDownLatch(1)
            var tray: WindowsTrayController? = null
            val server = DesktopWebServer(
                port = port,
                controller = controller,
                onStateChanged = { tray?.refresh() },
            )
            server.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false)
            val url = "http://127.0.0.1:${server.listeningPort}/"
            val trayCtrl = WindowsTrayController(controller, url) {
                server.stop()
                latch.countDown()
            }
            tray = trayCtrl
            Runtime.getRuntime().addShutdownHook(Thread {
                controller.disconnect()
                trayCtrl.remove()
                server.stop()
            })
            val trayOk = trayCtrl.installIfSupported()
            if (openBrowser) trayCtrl.openWebUi()
            println("TunXBox Desktop Web UI listening on $url (tray=$trayOk)")
            latch.await()
        }
        else -> {
            println("TunXBox Desktop (Windows MVP W1)")
            println("Usage: --print-sample-config | --check <config.json> | --serve [port] | --ui [port]")
        }
    }
}
