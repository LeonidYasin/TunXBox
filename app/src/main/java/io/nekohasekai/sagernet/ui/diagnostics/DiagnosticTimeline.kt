package io.nekohasekai.sagernet.ui.diagnostics

import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.preference.PublicDatabase
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors

/**
 * Cross-process sanitized connection lifecycle timeline stored in Room configurationStore.
 * Records major stages across :bg and main UI without retaining credentials or raw endpoints.
 */
object DiagnosticTimeline {
    private const val KEY = "tunxbox_diagnostic_timeline_v1"
    private const val MAX_EVENTS = 300
    private const val MAX_BYEDPI_LOG_BYTES = 64 * 1024L
    private val writeLock = Any()
    private val byeDpiLock = Any()
    private val asyncExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "tunxbox-timeline").apply { isDaemon = true }
    }

    data class Event(
        val at: Long,
        val process: String,
        val stage: String,
        val profileId: Long,
        val code: String,
        val detail: String = ""
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("at", at)
            .put("process", process)
            .put("stage", stage)
            .put("profileId", profileId)
            .put("code", code)
            .put("detail", DiagnosticLogRedactor.redactLine(detail, 180))

        companion object {
            fun fromJson(obj: JSONObject): Event? = runCatching {
                Event(
                    at = obj.getLong("at"),
                    process = obj.optString("process", "app"),
                    stage = obj.getString("stage"),
                    profileId = obj.optLong("profileId", 0L),
                    code = obj.optString("code", "INFO"),
                    detail = obj.optString("detail", "")
                )
            }.getOrNull()
        }
    }

    fun recordAsync(
        stage: String,
        code: String = "OK",
        profileId: Long = DataStore.currentProfile.coerceAtLeast(0L),
        detail: String = "",
        process: String = "app",
    ) {
        val at = System.currentTimeMillis()
        runCatching {
            asyncExecutor.execute {
                recordWithTimestamp(at, stage, code, profileId, detail, process)
            }
        }
    }

    fun record(
        stage: String,
        code: String = "OK",
        profileId: Long = DataStore.currentProfile.coerceAtLeast(0L),
        detail: String = "",
        process: String = "app"
    ) {
        recordWithTimestamp(System.currentTimeMillis(), stage, code, profileId, detail, process)
    }

    private fun recordWithTimestamp(
        at: Long,
        stage: String,
        code: String,
        profileId: Long,
        detail: String,
        process: String,
    ) {
        val event = Event(
            at = at,
            process = process,
            stage = stage.take(40),
            profileId = profileId,
            code = code.take(40),
            detail = DiagnosticLogRedactor.redactLine(detail, 180)
        )
        runCatching {
            synchronized(writeLock) {
                PublicDatabase.instance.runInTransaction {
                    val list = readUnsafe().toMutableList()
                    list.add(event)
                    val trimmed = if (list.size > MAX_EVENTS) list.takeLast(MAX_EVENTS) else list
                    val arr = JSONArray()
                    trimmed.forEach { arr.put(it.toJson()) }
                    DataStore.configurationStore.putString(KEY, arr.toString())
                }
            }
        }
    }

    fun appendByeDpiLogLine(line: String) {
        val clean = DiagnosticLogRedactor.redactLine(line, 240).trim()
        if (clean.isEmpty()) return
        runCatching {
            asyncExecutor.execute {
                runCatching {
                    synchronized(byeDpiLock) {
                        val file = File(SagerNet.application.cacheDir, "byedpi.log")
                        if (file.exists() && file.length() > MAX_BYEDPI_LOG_BYTES) {
                            val tail = file.readLines().takeLast(120).joinToString("\n") + "\n"
                            file.writeText(tail)
                        }
                        file.appendText("${System.currentTimeMillis()} $clean\n")
                    }
                }
            }
        }
    }

    fun readByeDpiLogLines(maxLines: Int = 100): List<String> = runCatching {
        synchronized(byeDpiLock) {
            val file = File(SagerNet.application.cacheDir, "byedpi.log")
            if (!file.isFile) emptyList() else file.readLines().takeLast(maxLines.coerceIn(1, 300))
        }
    }.getOrDefault(emptyList())

    fun read(): List<Event> = runCatching { readUnsafe() }.getOrDefault(emptyList())

    fun readSince(sinceAt: Long = 0L, limit: Int = MAX_EVENTS, stageFilter: String? = null): List<Event> {
        val normFilter = stageFilter?.trim()?.takeIf { it.isNotBlank() }?.uppercase()
        return read()
            .asSequence()
            .filter { it.at > sinceAt }
            .filter { normFilter == null || it.stage.uppercase().contains(normFilter) || it.code.uppercase().contains(normFilter) }
            .toList()
            .takeLast(limit.coerceIn(1, MAX_EVENTS))
    }

    fun toJsonArray(): JSONArray {
        val arr = JSONArray()
        read().forEach { arr.put(it.toJson()) }
        return arr
    }

    fun toJsonArraySince(sinceAt: Long = 0L, limit: Int = MAX_EVENTS, stageFilter: String? = null): JSONArray {
        val arr = JSONArray()
        readSince(sinceAt, limit, stageFilter).forEach { arr.put(it.toJson()) }
        return arr
    }

    fun clear() {
        runCatching { DataStore.configurationStore.remove(KEY) }
    }

    private fun readUnsafe(): List<Event> {
        val raw = DataStore.configurationStore.getString(KEY) ?: return emptyList()
        val arr = JSONArray(raw)
        val out = ArrayList<Event>(arr.length())
        for (i in 0 until arr.length()) {
            arr.optJSONObject(i)?.let { Event.fromJson(it)?.let(out::add) }
        }
        return out
    }
}
