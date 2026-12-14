package io.nekohasekai.sagernet.utils

import android.annotation.SuppressLint
import android.content.Intent
import android.os.Build
import android.util.Log
import com.jakewharton.processphoenix.ProcessPhoenix
import io.nekohasekai.sagernet.BuildConfig
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.database.preference.PublicDatabase
import io.nekohasekai.sagernet.ktx.Logs
import io.nekohasekai.sagernet.ktx.app
import io.nekohasekai.sagernet.ui.BlankActivity
import io.nekohasekai.sagernet.ui.diagnostics.DiagnosticTimeline
import java.io.BufferedReader
import java.io.File
import java.io.IOException
import java.io.InputStreamReader
import java.text.SimpleDateFormat
import java.util.*
import java.util.regex.Pattern

object CrashHandler : Thread.UncaughtExceptionHandler {

    private const val CRASH_LOG_FILE = "last_crash.log"
    private const val MAX_CRASH_FILE_BYTES = 32 * 1024
    private val crashFileLock = Any()

    @Suppress("UNNECESSARY_SAFE_CALL")
    override fun uncaughtException(thread: Thread, throwable: Throwable) {
        // note: libc / go panic is in android log

        try {
            Log.e(thread.toString(), throwable.stackTraceToString())
        } catch (e: Exception) {
        }

        try {
            Logs.e(thread.toString())
            Logs.e(throwable.stackTraceToString())
        } catch (e: Exception) {
        }

        // Persist independently of neko.log so logLevel=0 or :bg LogWriter.Truncate never loses the stacktrace.
        try {
            val report = formatCrashRecord(thread, throwable)
            appendCrashEntry(crashLogFile(), report)
        } catch (_: Exception) {
        }

        try {
            val processTag = if (runCatching { SagerNet.application.isBgProcess }.getOrDefault(false)) "bg" else "ui"
            DiagnosticTimeline.record(
                stage = "CRASH",
                code = "UNCAUGHT",
                detail = "${throwable.javaClass.simpleName}: ${throwable.message ?: ""}",
                process = processTag,
            )
        } catch (_: Exception) {
        }

        ProcessPhoenix.triggerRebirth(app, Intent(app, BlankActivity::class.java).apply {
            putExtra("sendLog", "TunXBox Crash")
        })
    }

    internal fun crashLogFile(baseDir: File = app.filesDir): File = File(baseDir, CRASH_LOG_FILE)

    internal fun formatCrashRecord(thread: Thread, throwable: Throwable): String = buildString {
        append("=== TunXBox Crash ").append(getCurrentMilliSecondUTCTimeStamp()).append(" ===\n")
        append("Version: ").append(BuildConfig.VERSION_NAME).append(" (").append(BuildConfig.VERSION_CODE).append(")\n")
        append("Process: ").append(runCatching { SagerNet.application.process }.getOrDefault("unknown")).append('\n')
        append("Thread: ").append(thread.name).append(" (id=").append(thread.id).append(")\n")
        append(formatThrowable(throwable)).append('\n')
    }

    internal fun appendCrashEntry(file: File, entryText: String, maxBytes: Int = MAX_CRASH_FILE_BYTES) {
        synchronized(crashFileLock) {
            file.parentFile?.mkdirs()
            val clippedEntry = if (entryText.length > maxBytes) {
                entryText.take(maxBytes)
            } else {
                entryText
            }
            val existing = if (file.isFile) file.readText(Charsets.UTF_8) else ""
            val combined = if (existing.isBlank()) clippedEntry else "$existing\n$clippedEntry"
            val kept = if (combined.length <= maxBytes) {
                combined
            } else if (clippedEntry.length >= maxBytes) {
                clippedEntry
            } else {
                // Keep the entire newest crash entry and at most the tail of earlier history that fits cleanly.
                val remaining = (maxBytes - clippedEntry.length - 1).coerceAtLeast(0)
                if (remaining == 0 || existing.isBlank()) {
                    clippedEntry
                } else {
                    val tailStart = (existing.length - remaining).coerceAtLeast(0)
                    val newlineSplit = existing.indexOf('\n', tailStart)
                    val trimmedOld = if (newlineSplit in 0 until existing.length - 1) {
                        existing.substring(newlineSplit + 1)
                    } else {
                        ""
                    }
                    if (trimmedOld.isBlank()) clippedEntry else "$trimmedOld\n$clippedEntry"
                }
            }
            val tmp = File(file.parentFile, "${file.name}.tmp")
            tmp.writeText(kept, Charsets.UTF_8)
            if (!tmp.renameTo(file)) {
                file.writeText(kept, Charsets.UTF_8)
                tmp.delete()
            }
        }
    }

    fun readCrashReport(maxBytes: Int = MAX_CRASH_FILE_BYTES, baseDir: File = app.filesDir): String {
        synchronized(crashFileLock) {
            val file = crashLogFile(baseDir)
            if (!file.isFile) return ""
            val text = runCatching { file.readText(Charsets.UTF_8) }.getOrDefault("")
            return if (text.length > maxBytes) text.takeLast(maxBytes) else text
        }
    }

    fun readCrashLines(maxLines: Int = 200, baseDir: File = app.filesDir): List<String> {
        val text = readCrashReport(baseDir = baseDir)
        if (text.isBlank()) return emptyList()
        return text.lineSequence()
            .filter { it.isNotBlank() }
            .toList()
            .takeLast(maxLines.coerceIn(1, 300))
    }

    fun formatThrowable(throwable: Throwable): String {
        var format = throwable.javaClass.name
        val message = throwable.message
        if (!message.isNullOrBlank()) {
            format += ": $message"
        }
        format += "\n"

        format += throwable.stackTrace.joinToString("\n") {
            "    at ${it.className}.${it.methodName}(${it.fileName}:${if (it.isNativeMethod) "native" else it.lineNumber})"
        }

        val cause = throwable.cause
        if (cause != null) {
            format += "\n\nCaused by: " + formatThrowable(cause)
        }

        return format
    }

    fun buildReportHeader(): String {
        var report = ""
        report += "TunXBox for Android ${SagerNet.appVersionNameForDisplay} (${BuildConfig.VERSION_CODE})\n"
        report += "Date: ${getCurrentMilliSecondUTCTimeStamp()}\n\n"
        report += "OS_VERSION: ${getSystemPropertyWithAndroidAPI("os.version")}\n"
        report += "SDK_INT: ${Build.VERSION.SDK_INT}\n"
        report += if ("REL" == Build.VERSION.CODENAME) {
            "RELEASE: ${Build.VERSION.RELEASE}"
        } else {
            "CODENAME: ${Build.VERSION.CODENAME}"
        } + "\n"
        report += "ID: ${Build.ID}\n"
        report += "DISPLAY: ${Build.DISPLAY}\n"
        report += "INCREMENTAL: ${Build.VERSION.INCREMENTAL}\n"

        val systemProperties = getSystemProperties()

        report += "SECURITY_PATCH: ${systemProperties.getProperty("ro.build.version.security_patch")}\n"
        report += "IS_DEBUGGABLE: ${systemProperties.getProperty("ro.debuggable")}\n"
        report += "IS_EMULATOR: ${systemProperties.getProperty("ro.boot.qemu")}\n"
        report += "IS_TREBLE_ENABLED: ${systemProperties.getProperty("ro.treble.enabled")}\n"

        report += "TYPE: ${Build.TYPE}\n"
        report += "TAGS: ${Build.TAGS}\n\n"

        report += "MANUFACTURER: ${Build.MANUFACTURER}\n"
        report += "BRAND: ${Build.BRAND}\n"
        report += "MODEL: ${Build.MODEL}\n"
        report += "PRODUCT: ${Build.PRODUCT}\n"
        report += "BOARD: ${Build.BOARD}\n"
        report += "HARDWARE: ${Build.HARDWARE}\n"
        report += "DEVICE: ${Build.DEVICE}\n"
        report += "SUPPORTED_ABIS: ${
            Build.SUPPORTED_ABIS.filter { it.isNotBlank() }.joinToString(", ")
        }\n\n"


        try {
            report += "Settings: \n"
            for (pair in PublicDatabase.kvPairDao.all()) {
                report += "\n"
                report += pair.key + ": " + pair.toString()
            }
        } catch (e: Exception) {
            report += "Export settings failed: " + formatThrowable(e)
        }

        report += "\n\n"

        return report
    }

    private fun getSystemProperties(): Properties {
        val systemProperties = Properties()

        // getprop commands returns values in the format `[key]: [value]`
        // Regex matches string starting with a literal `[`,
        // followed by one or more characters that do not match a closing square bracket as the key,
        // followed by a literal `]: [`,
        // followed by one or more characters as the value,
        // followed by string ending with literal `]`
        // multiline values will be ignored
        val propertiesPattern = Pattern.compile("^\\[([^]]+)]: \\[(.+)]$")
        try {
            val process = ProcessBuilder().command("/system/bin/getprop")
                .redirectErrorStream(true)
                .start()
            val inputStream = process.inputStream
            val bufferedReader = BufferedReader(InputStreamReader(inputStream))
            var line: String?
            var key: String
            var value: String
            while (bufferedReader.readLine().also { line = it } != null) {
                val matcher = propertiesPattern.matcher(line)
                if (matcher.matches()) {
                    key = matcher.group(1)
                    value = matcher.group(2)
                    if (key != null && value != null && !key.isEmpty() && !value.isEmpty()) systemProperties[key] =
                        value
                }
            }
            bufferedReader.close()
            process.destroy()
        } catch (e: IOException) {
            Logs.e(
                "Failed to get run \"/system/bin/getprop\" to get system properties.", e
            )
        }

        //for (String key : systemProperties.stringPropertyNames()) {
        //    Logger.logVerbose(key + ": " +  systemProperties.get(key));
        //}
        return systemProperties
    }

    private fun getSystemPropertyWithAndroidAPI(property: String): String? {
        return try {
            System.getProperty(property)
        } catch (e: Exception) {
            Logs.e("Failed to get system property \"" + property + "\":" + e.message)
            null
        }
    }

    @SuppressLint("SimpleDateFormat")
    private fun getCurrentMilliSecondUTCTimeStamp(): String {
        val df = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS z")
        df.timeZone = TimeZone.getTimeZone("UTC")
        return df.format(Date())
    }

}
