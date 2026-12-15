package io.nekohasekai.sagernet.desktop

import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit

/**
 * Supervises the native tunxbox-core (.exe) process built from libcore/cmd/tunxbox-core.
 */
class WindowsCoreProcess(
    private val executablePath: String = defaultExecutableName(),
) {
    @Volatile
    private var process: Process? = null

    fun isRunning(): Boolean = process?.isAlive == true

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

    fun start(configFile: File) {
        stop()
        process = ProcessBuilder(executablePath, "run", "-c", configFile.absolutePath)
            .redirectErrorStream(true)
            .start()
    }

    fun stop() {
        val p = process ?: return
        process = null
        p.destroy()
        if (!p.waitFor(5, TimeUnit.SECONDS)) {
            p.destroyForcibly()
        }
    }

    companion object {
        fun defaultExecutableName(): String {
            val os = System.getProperty("os.name").orEmpty().lowercase()
            return if ("win" in os) "tunxbox-core.exe" else "tunxbox-core"
        }
    }
}
