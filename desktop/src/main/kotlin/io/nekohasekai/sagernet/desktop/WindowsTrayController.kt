package io.nekohasekai.sagernet.desktop

import java.awt.Color
import java.awt.Desktop
import java.awt.GraphicsEnvironment
import java.awt.MenuItem
import java.awt.PopupMenu
import java.awt.RenderingHints
import java.awt.SystemTray
import java.awt.TrayIcon
import java.awt.image.BufferedImage
import java.net.URI
import javax.swing.SwingUtilities

/**
 * Lightweight AWT System Tray integration for Windows (no extra native UI dependencies).
 * Falls back cleanly in headless environments.
 */
class WindowsTrayController(
    private val controller: DesktopController,
    private val webUrl: String,
    private val onExitRequested: () -> Unit,
) {
    private var trayIcon: TrayIcon? = null
    private var connectItem: MenuItem? = null
    private var proxyItem: MenuItem? = null

    fun installIfSupported(): Boolean {
        if (GraphicsEnvironment.isHeadless() || !SystemTray.isSupported()) {
            return false
        }
        SwingUtilities.invokeLater {
            runCatching {
                val popup = PopupMenu()
                val openUi = MenuItem("Open TunXBox Web UI").apply {
                    addActionListener { openWebUi() }
                }
                val conn = MenuItem("Connect").apply {
                    addActionListener {
                        if (controller.isRunning()) controller.disconnect() else controller.connect()
                        refresh()
                    }
                }
                val proxy = MenuItem("Toggle System Proxy").apply {
                    addActionListener {
                        controller.toggleSystemProxyOnly()
                        refresh()
                    }
                }
                val exit = MenuItem("Exit").apply {
                    addActionListener {
                        controller.disconnect()
                        remove()
                        onExitRequested()
                    }
                }
                popup.add(openUi)
                popup.addSeparator()
                popup.add(conn)
                popup.add(proxy)
                popup.addSeparator()
                popup.add(exit)

                val icon = TrayIcon(renderIcon(connected = false), "TunXBox Desktop", popup).apply {
                    isImageAutoSize = true
                    addActionListener { openWebUi() }
                }
                SystemTray.getSystemTray().add(icon)
                trayIcon = icon
                connectItem = conn
                proxyItem = proxy
                refresh()
            }
        }
        return true
    }

    fun refresh() {
        val icon = trayIcon ?: return
        val running = controller.isRunning()
        val proxyOn = controller.isSystemProxyActive()
        SwingUtilities.invokeLater {
            icon.image = renderIcon(running)
            icon.toolTip = "TunXBox Desktop · ${if (running) "Connected" else "Disconnected"}"
            connectItem?.label = if (running) "Disconnect" else "Connect"
            proxyItem?.label = if (proxyOn) "Disable System Proxy" else "Enable System Proxy"
        }
    }

    fun remove() {
        val icon = trayIcon ?: return
        trayIcon = null
        runCatching { SystemTray.getSystemTray().remove(icon) }
    }

    fun openWebUi() {
        runCatching {
            val edge = findEdgeExecutable()
            if (edge != null) {
                ProcessBuilder(edge, "--app=$webUrl").start()
                return
            }
            if (Desktop.isDesktopSupported()) {
                Desktop.getDesktop().browse(URI(webUrl))
            }
        }
    }

    private fun findEdgeExecutable(): String? {
        val os = System.getProperty("os.name").orEmpty().lowercase()
        if ("win" !in os) return null
        val candidates = listOf(
            "C:\\Program Files (x86)\\Microsoft\\Edge\\Application\\msedge.exe",
            "C:\\Program Files\\Microsoft\\Edge\\Application\\msedge.exe",
        )
        return candidates.firstOrNull { java.io.File(it).isFile }
    }

    private fun renderIcon(connected: Boolean): BufferedImage {
        val img = BufferedImage(16, 16, BufferedImage.TYPE_INT_ARGB)
        val g = img.createGraphics()
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        g.color = if (connected) Color(34, 197, 94) else Color(56, 189, 248)
        g.fillRoundRect(1, 1, 14, 14, 4, 4)
        g.color = Color(11, 18, 32)
        g.fillOval(4, 4, 8, 8)
        g.dispose()
        return img
    }
}
