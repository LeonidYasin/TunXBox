package io.nekohasekai.sagernet.desktop

import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit

interface CommandRunner {
    fun run(command: List<String>, timeoutSeconds: Long = 10): Pair<Int, String>
}

object SystemCommandRunner : CommandRunner {
    override fun run(command: List<String>, timeoutSeconds: Long): Pair<Int, String> {
        val proc = ProcessBuilder(command).redirectErrorStream(true).start()
        val output = BufferedReader(InputStreamReader(proc.inputStream)).use { it.readText() }
        if (!proc.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
            proc.destroyForcibly()
            return -1 to output
        }
        return proc.exitValue() to output
    }
}

data class ProxySnapshot(
    val enabled: Boolean,
    val server: String?,
    val overrideList: String?,
)

/**
 * Manages Windows per-user WinINet HTTP/SOCKS system proxy without admin privileges.
 * Saves the pre-existing state before activating and restores it cleanly on disconnect/exit.
 */
class WindowsSystemProxy(
    private val runner: CommandRunner = SystemCommandRunner,
    private val isWindowsOverride: Boolean? = null,
) {
    private var savedSnapshot: ProxySnapshot? = null
    @Volatile
    var active: Boolean = false
        private set

    private fun isWindows(): Boolean = isWindowsOverride
        ?: System.getProperty("os.name").orEmpty().lowercase().contains("win")

    fun enable(port: Int, ruProtection: Boolean = true, host: String = "127.0.0.1"): Boolean {
        if (!isWindows()) {
            active = true
            return true
        }
        if (savedSnapshot == null) {
            savedSnapshot = querySnapshot()
        }
        val overrideValue = buildBypassList(ruProtection)
        val ok1 = regAdd("ProxyEnable", "REG_DWORD", "1")
        val ok2 = regAdd("ProxyServer", "REG_SZ", "$host:$port")
        val ok3 = regAdd("ProxyOverride", "REG_SZ", overrideValue)
        refreshWinInet()
        active = ok1 && ok2 && ok3
        return active
    }

    fun disableAndRestore(): Boolean {
        if (!isWindows()) {
            active = false
            return true
        }
        val prev = savedSnapshot
        savedSnapshot = null
        val ok = if (prev != null) {
            val a = regAdd("ProxyEnable", "REG_DWORD", if (prev.enabled) "1" else "0")
            val b = if (!prev.server.isNullOrBlank()) regAdd("ProxyServer", "REG_SZ", prev.server) else true
            val c = if (!prev.overrideList.isNullOrBlank()) regAdd("ProxyOverride", "REG_SZ", prev.overrideList) else true
            a && b && c
        } else {
            regAdd("ProxyEnable", "REG_DWORD", "0")
        }
        refreshWinInet()
        active = false
        return ok
    }

    fun querySnapshot(): ProxySnapshot {
        val (code, raw) = runner.run(listOf("reg", "query", REG_KEY))
        if (code != 0) return ProxySnapshot(enabled = false, server = null, overrideList = null)
        return parseRegQuery(raw)
    }

    private fun regAdd(name: String, type: String, value: String): Boolean {
        val (code, _) = runner.run(
            listOf("reg", "add", REG_KEY, "/v", name, "/t", type, "/d", value, "/f"),
        )
        return code == 0
    }

    private fun refreshWinInet() {
        val script = """
            Add-Type -TypeDefinition '
            using System;
            using System.Runtime.InteropServices;
            public static class WinInet {
                [DllImport("wininet.dll", SetLastError = true)]
                public static extern bool InternetSetOption(IntPtr hInternet, int dwOption, IntPtr lpBuffer, int dwBufferLength);
            }';
            [WinInet]::InternetSetOption([IntPtr]::Zero, 39, [IntPtr]::Zero, 0) | Out-Null;
            [WinInet]::InternetSetOption([IntPtr]::Zero, 37, [IntPtr]::Zero, 0) | Out-Null;
        """.trimIndent().replace('\n', ' ')
        runCatching {
            runner.run(listOf("powershell", "-NoProfile", "-ExecutionPolicy", "Bypass", "-Command", script), 8)
        }
    }

    companion object {
        const val REG_KEY = "HKCU\\Software\\Microsoft\\Windows\\CurrentVersion\\Internet Settings"

        fun buildBypassList(ruProtection: Boolean): String {
            val base = mutableListOf(
                "localhost",
                "127.*",
                "10.*",
                "172.16.*",
                "172.17.*",
                "172.18.*",
                "172.19.*",
                "172.2*.*",
                "172.30.*",
                "172.31.*",
                "192.168.*",
            )
            if (ruProtection) {
                base += listOf("*.ru", "*.рф", "*.xn--p1ai", "*.su")
            }
            base += "<local>"
            return base.joinToString(";")
        }

        internal fun parseRegQuery(output: String): ProxySnapshot {
            var enabled = false
            var server: String? = null
            var overrideList: String? = null
            for (line in output.lines()) {
                val trimmed = line.trim()
                val parts = trimmed.split(Regex("\\s+"), limit = 3)
                if (parts.size < 3) continue
                when (parts[0]) {
                    "ProxyEnable" -> enabled = parts[2].equals("0x1", ignoreCase = true) || parts[2] == "1"
                    "ProxyServer" -> server = parts[2]
                    "ProxyOverride" -> overrideList = parts[2]
                }
            }
            return ProxySnapshot(enabled = enabled, server = server, overrideList = overrideList)
        }
    }
}
