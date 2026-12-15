package io.nekohasekai.sagernet.desktop

import java.io.File

data class WindowsServiceStatus(
    val installed: Boolean,
    val running: Boolean,
    val daemonReachable: Boolean,
)

/**
 * Windows OS network, elevation, physical DNS detection, and SCM service installation helpers.
 */
object WindowsSystemNetwork {

    fun isWindows(): Boolean =
        System.getProperty("os.name").orEmpty().lowercase().contains("win")

    fun defaultDaemonTokenFile(): File {
        return if (isWindows()) {
            val progData = System.getenv("ProgramData")?.takeIf { it.isNotBlank() } ?: "C:\\ProgramData"
            File(progData, "TunXBox\\daemon-token")
        } else {
            File(System.getProperty("user.home"), ".config/tunxbox/daemon-token")
        }
    }

    /**
     * Queries physical IPv4 DNS server (avoiding TUN loops when Wintun is active).
     * Falls back to "local" when no explicit physical IPv4 resolver can be determined.
     */
    fun detectPhysicalIpv4Dns(runner: CommandRunner = SystemCommandRunner): String {
        if (!isWindows()) return "local"
        val cmd = listOf(
            "powershell",
            "-NoProfile",
            "-ExecutionPolicy",
            "Bypass",
            "-Command",
            "Get-DnsClientServerAddress -AddressFamily IPv4 | Where-Object { \$_.InterfaceAlias -notlike '*TunXBox*' -and \$_.InterfaceAlias -notlike '*Loopback*' } | Select-Object -ExpandProperty ServerAddresses",
        )
        val (code, out) = runCatching { runner.run(cmd, 5) }.getOrDefault(-1 to "")
        if (code != 0) return "local"
        return parseDnsServers(out).firstOrNull() ?: "local"
    }

    internal fun parseDnsServers(rawOutput: String): List<String> {
        val ipv4 = Regex("""^(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})$""")
        return rawOutput.lines()
            .map { it.trim() }
            .filter { line ->
                val m = ipv4.matchEntire(line) ?: return@filter false
                val octets = (1..4).map { m.groupValues[it].toInt() }
                octets.all { it in 0..255 } && line != "127.0.0.1" && line != "0.0.0.0" && !line.startsWith("172.19.0.")
            }
            .distinct()
    }

    fun queryServiceState(runner: CommandRunner = SystemCommandRunner): Pair<Boolean, Boolean> {
        if (!isWindows()) return false to false
        val (code, out) = runCatching { runner.run(listOf("sc", "query", "TunXBoxService"), 5) }.getOrDefault(1 to "")
        if (code != 0) return false to false
        val running = out.contains("RUNNING", ignoreCase = true)
        return true to running
    }

    fun installServiceWithUac(
        coreExecutablePath: String,
        runner: CommandRunner = SystemCommandRunner,
    ): Pair<Int, String> {
        if (!isWindows()) return -1 to "Windows Service installation is only supported on Windows"
        val escapedPath = File(coreExecutablePath).absolutePath.replace("'", "''")
        val cmd = listOf(
            "powershell",
            "-NoProfile",
            "-ExecutionPolicy",
            "Bypass",
            "-Command",
            "Start-Process -FilePath '$escapedPath' -ArgumentList 'service','install' -Verb RunAs -Wait",
        )
        return runner.run(cmd, 30)
    }

    fun launchElevatedCoreRun(
        coreExecutablePath: String,
        configFile: File,
        runner: CommandRunner = SystemCommandRunner,
    ): Pair<Int, String> {
        if (!isWindows()) return -1 to "Elevation only needed on Windows"
        val escapedCore = File(coreExecutablePath).absolutePath.replace("'", "''")
        val escapedCfg = configFile.absolutePath.replace("'", "''")
        val cmd = listOf(
            "powershell",
            "-NoProfile",
            "-ExecutionPolicy",
            "Bypass",
            "-Command",
            "Start-Process -FilePath '$escapedCore' -ArgumentList 'run','-c','$escapedCfg' -Verb RunAs -WindowStyle Hidden",
        )
        return runner.run(cmd, 20)
    }
}
