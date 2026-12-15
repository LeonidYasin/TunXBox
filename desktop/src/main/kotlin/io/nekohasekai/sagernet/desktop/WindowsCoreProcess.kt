package io.nekohasekai.sagernet.desktop

import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.util.Collections
import java.util.concurrent.TimeUnit

/**
 * Supervises native tunxbox-core (.exe) (daemon or run mode) and ciadpi (.exe) child processes.
 */
class WindowsCoreProcess(
    private val executablePath: String = resolveBundledExecutable(defaultExecutableName()),
    private val byeDpiPath: String = resolveBundledExecutable(defaultByeDpiName()),
) {
    @Volatile
    private var process: Process? = null
    @Volatile
    private var byeDpiProcess: Process? = null
    private val logLines = Collections.synchronizedList(ArrayList<String>())
    private val maxLogLines = 300

    fun isRunning(): Boolean = process?.isAlive == true

    fun isByeDpiRunning(): Boolean = byeDpiProcess?.isAlive == true

    fun coreExecutablePath(): String = executablePath

    fun byeDpiExecutablePath(): String = byeDpiPath

    fun isByeDpiAvailable(): Boolean = File(byeDpiPath).isFile

    fun recentLogs(limit: Int = 100): List<String> = synchronized(logLines) {
        if (logLines.size <= limit) logLines.toList() else logLines.takeLast(limit)
    }

    private fun appendLog(line: String) {
        synchronized(logLines) {
            logLines += line
            while (logLines.size > maxLogLines) {
                logLines.removeAt(0)
            }
        }
    }

    fun checkConfig(configFile: File, timeoutSeconds: Long = 15): Pair<Int, String> {
        val proc = ProcessBuilder(executablePath, "check", "-c", configFile.absolutePath)
            .redirectErrorStream(true)
            .start()
        val output = BufferedReader(InputStreamReader(proc.inputStream)).use { it.readText() }
        val finished = proc.waitFor(timeoutSeconds, TimeUnit.SECONDS)
        if (!finished) {
            proc.destroyForcibly()
            return -1 to "tunxbox-core check timed out\n$output"
        }
        return proc.exitValue() to output.trim()
    }

    fun startByeDpiIfRequested(startByeDpi: Boolean, byeDpiPort: Int, byeDpiArgs: String) {
        stopByeDpi()
        if (startByeDpi && File(byeDpiPath).isFile) {
            val args = mutableListOf(byeDpiPath, "--ip", "127.0.0.1", "--port", byeDpiPort.toString())
            byeDpiArgs.split(Regex("\\s+")).filterTo(args) { it.isNotBlank() }
            val dp = ProcessBuilder(args).redirectErrorStream(true).start()
            byeDpiProcess = dp
            drainAsync("ciadpi", dp)
        }
    }

    fun startDaemon(listenAddr: String, tokenFile: File, startByeDpi: Boolean = false, byeDpiPort: Int = 10809, byeDpiArgs: String = "-Ku -a1 -An -o1 -s5 -r1+s -d1") {
        stop()
        startByeDpiIfRequested(startByeDpi, byeDpiPort, byeDpiArgs)
        val proc = ProcessBuilder(executablePath, "daemon", "--listen", listenAddr, "--token-file", tokenFile.absolutePath)
            .redirectErrorStream(true)
            .start()
        process = proc
        drainAsync("core", proc)
    }

    fun start(configFile: File, startByeDpi: Boolean = false, byeDpiPort: Int = 10809, byeDpiArgs: String = "-Ku -a1 -An -o1 -s5 -r1+s -d1") {
        stop()
        startByeDpiIfRequested(startByeDpi, byeDpiPort, byeDpiArgs)
        val proc = ProcessBuilder(executablePath, "run", "-c", configFile.absolutePath)
            .redirectErrorStream(true)
            .start()
        process = proc
        drainAsync("core", proc)
    }

    private fun drainAsync(prefix: String, proc: Process) {
        Thread({
            runCatching {
                BufferedReader(InputStreamReader(proc.inputStream)).useLines { lines ->
                    lines.forEach { appendLog("[$prefix] $it") }
                }
            }
        }, "tunxbox-$prefix-log").apply {
            isDaemon = true
            start()
        }
    }

    fun stopByeDpi() {
        val b = byeDpiProcess
        byeDpiProcess = null
        if (b != null) {
            b.destroy()
            if (!b.waitFor(3, TimeUnit.SECONDS)) b.destroyForcibly()
        }
    }

    fun stop() {
        val p = process
        process = null
        if (p != null) {
            p.destroy()
            if (!p.waitFor(5, TimeUnit.SECONDS)) p.destroyForcibly()
        }
        stopByeDpi()
    }

    companion object {
        fun defaultExecutableName(): String {
            val os = System.getProperty("os.name").orEmpty().lowercase()
            return if ("win" in os) "tunxbox-core.exe" else "tunxbox-core"
        }

        fun defaultByeDpiName(): String {
            val os = System.getProperty("os.name").orEmpty().lowercase()
            return if ("win" in os) "ciadpi.exe" else "ciadpi"
        }

        fun resolveBundledExecutable(name: String): String {
            val codeDir = runCatching {
                File(WindowsCoreProcess::class.java.protectionDomain.codeSource.location.toURI()).parentFile
            }.getOrNull()
            val candidates = listOfNotNull(
                File(name),
                File("bin", name),
                File("desktop/build", name),
                File("desktop/build/install/desktop/bin", name),
                codeDir?.let { File(it, name) },
                codeDir?.parentFile?.let { File(it, name) },
                codeDir?.parentFile?.let { File(it, "bin/$name") },
                File(System.getProperty("user.dir"), name),
            )
            return candidates.firstOrNull { it.isFile }?.absolutePath ?: name
        }
    }
}
