package io.nekohasekai.sagernet.ui.tv

import android.content.Context
import android.text.format.Formatter
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.database.preference.PublicDatabase
import org.json.JSONArray
import org.json.JSONObject
import java.util.Calendar
import java.util.Locale

/**
 * Cross-process persistent store of accumulated [ProfileQualityStats] in Room configurationStore.
 * Survives app restarts and shares live (:bg) and bypass (UI) observations safely.
 */
object ProfileQualityStore {
    private const val KEY = "tunxbox_profile_quality_history_v1"
    private const val MAX_PROFILES = 256
    private val lock = Any()

    fun read(profileId: Long): ProfileQualityStats? {
        if (profileId <= 0L) return null
        return synchronized(lock) { readAllLocked()[profileId] }
    }

    fun readAll(): Map<Long, ProfileQualityStats> = synchronized(lock) { readAllLocked() }

    fun recordProbeResult(
        profileId: Long,
        available: Boolean,
        latencyMs: Int,
        spreadMs: Int? = null,
        tcpMs: Int? = null,
        failureCategory: String? = null,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        if (profileId <= 0L) return
        val hour = Calendar.getInstance().apply { timeInMillis = nowMs }.get(Calendar.HOUR_OF_DAY)
        updateLocked(profileId) { current ->
            current.withProbe(available, latencyMs, spreadMs, tcpMs, failureCategory, hour, nowMs)
        }
    }

    fun recordSessionStart(profileId: Long, nowMs: Long = System.currentTimeMillis()) {
        if (profileId <= 0L) return
        updateLocked(profileId) { it.withSessionStart(nowMs) }
    }

    fun recordSessionUptime(profileId: Long, deltaConnectedMs: Long, currentStretchMs: Long) {
        if (profileId <= 0L || deltaConnectedMs <= 0L) return
        updateLocked(profileId) { it.withSessionUptime(deltaConnectedMs, currentStretchMs) }
    }

    fun recordBandwidth(
        profileId: Long,
        rxRateBps: Long,
        txRateBps: Long,
        deltaRxBytes: Long,
        deltaTxBytes: Long,
    ) {
        if (profileId <= 0L) return
        if (rxRateBps <= 0L && txRateBps <= 0L && deltaRxBytes <= 0L && deltaTxBytes <= 0L) return
        updateLocked(profileId) { it.withBandwidth(rxRateBps, txRateBps, deltaRxBytes, deltaTxBytes) }
    }

    fun recordDrop(profileId: Long, nowMs: Long = System.currentTimeMillis()) {
        if (profileId <= 0L) return
        updateLocked(profileId) { it.withDrop(nowMs) }
    }

    fun clearAll() {
        synchronized(lock) {
            runCatching { DataStore.configurationStore.remove(KEY) }
        }
    }

    fun sortEntities(entities: List<ProxyEntity>, nowMs: Long = System.currentTimeMillis()): List<ProxyEntity> {
        val stats = readAll()
        val real = entities.filter { ProfileCatalogPolicy.isEligibleFailoverProfile(it.toFailoverCandidateInfo()) }
        val notices = entities.filterNot { ProfileCatalogPolicy.isEligibleFailoverProfile(it.toFailoverCandidateInfo()) }
        val sortedReal = TvProfileQualityScorer.sort(
            items = real,
            idOf = { it.id },
            pingOf = { it.ping },
            statusOf = { it.status },
            statsById = stats,
            nowMs = nowMs,
        )
        return sortedReal + notices
    }

    fun formatSummary(context: Context, entity: ProxyEntity): String {
        val stats = read(entity.id)
        if (stats == null && entity.status == 0) {
            return context.getString(R.string.tv_quality_history_none)
        }
        val effective = stats ?: ProfileQualityStats(entity.id)
        val score = TvProfileQualityScorer.score(effective, entity.ping, entity.status, System.currentTimeMillis())
        val rttText = when {
            effective.ewmaRttMs > 0 -> "${effective.ewmaRttMs} ms"
            entity.ping > 0 -> "${entity.ping} ms"
            else -> "—"
        }
        val jitterText = if (effective.lastSpreadMs > 0) "${effective.lastSpreadMs} ms" else "—"
        val uptimeText = formatDuration(effective.totalConnectedMs)
        val rxRateText = if (effective.ewmaRxBps > 0L) Formatter.formatFileSize(context, effective.ewmaRxBps) + "/s" else "—"
        val peakRxText = if (effective.peakRxBps > 0L) Formatter.formatFileSize(context, effective.peakRxBps) + "/s" else "—"
        val txRateText = if (effective.ewmaTxBps > 0L) Formatter.formatFileSize(context, effective.ewmaTxBps) + "/s" else "—"
        val hours = TvProfileQualityScorer.bestHours(effective)
        val hoursText = if (hours.isEmpty()) "—" else hours.joinToString(", ") { String.format(Locale.US, "%02d:00", it) }
        return context.getString(
            R.string.tv_quality_history_body,
            score,
            effective.checksPassed,
            effective.checksTotal,
            rttText,
            jitterText,
            uptimeText,
            effective.sessionCount,
            effective.dropCount,
            rxRateText,
            peakRxText,
            txRateText,
            hoursText,
        )
    }

    private fun formatDuration(ms: Long): String {
        val totalSeconds = (ms / 1000L).coerceAtLeast(0L)
        val hours = totalSeconds / 3600L
        val minutes = (totalSeconds % 3600L) / 60L
        val seconds = totalSeconds % 60L
        return when {
            hours > 0L -> "${hours}h ${minutes}m"
            minutes > 0L -> "${minutes}m ${seconds}s"
            else -> "${seconds}s"
        }
    }

    private fun updateLocked(profileId: Long, transform: (ProfileQualityStats) -> ProfileQualityStats) {
        synchronized(lock) {
            runCatching {
                PublicDatabase.instance.runInTransaction {
                    val map = readAllLocked().toMutableMap()
                    val current = map[profileId] ?: ProfileQualityStats(profileId)
                    map[profileId] = transform(current)
                    writeAllLocked(map)
                }
            }
        }
    }

    private fun readAllLocked(): Map<Long, ProfileQualityStats> {
        val raw = runCatching { DataStore.configurationStore.getString(KEY) }.getOrNull()
        if (raw.isNullOrBlank()) return emptyMap()
        return runCatching {
            val root = JSONObject(raw)
            val out = LinkedHashMap<Long, ProfileQualityStats>()
            val keys = root.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val id = key.toLongOrNull() ?: continue
                val obj = root.optJSONObject(key) ?: continue
                out[id] = fromJson(id, obj)
            }
            out
        }.getOrDefault(emptyMap())
    }

    private fun writeAllLocked(map: Map<Long, ProfileQualityStats>) {
        val trimmed = if (map.size > MAX_PROFILES) {
            map.entries
                .sortedByDescending { maxOf(it.value.lastCheckAtMs, it.value.lastConnectedAtMs) }
                .take(MAX_PROFILES)
                .associate { it.key to it.value }
        } else map
        val root = JSONObject()
        trimmed.forEach { (id, stats) -> root.put(id.toString(), toJson(stats)) }
        DataStore.configurationStore.putString(KEY, root.toString())
    }

    private fun toJson(s: ProfileQualityStats): JSONObject = JSONObject().apply {
        put("ct", s.checksTotal)
        put("cp", s.checksPassed)
        put("cf", s.consecutiveFailures)
        put("er", s.ewmaRttMs)
        put("lr", s.lastRttMs)
        put("br", s.bestRttMs)
        put("ls", s.lastSpreadMs)
        put("lt", s.lastTcpMs)
        put("lca", s.lastCheckAtMs)
        put("lsa", s.lastSuccessAtMs)
        put("lfa", s.lastFailureAtMs)
        s.lastFailureCategory?.let { put("lfc", it) }
        put("sc", s.sessionCount)
        put("tcm", s.totalConnectedMs)
        put("lum", s.longestUptimeMs)
        put("lcna", s.lastConnectedAtMs)
        put("dc", s.dropCount)
        put("lda", s.lastDropAtMs)
        put("erx", s.ewmaRxBps)
        put("etx", s.ewmaTxBps)
        put("prx", s.peakRxBps)
        put("ptx", s.peakTxBps)
        put("trx", s.totalRxBytes)
        put("ttx", s.totalTxBytes)
        put("ho", JSONArray(s.hourlyOk))
        put("hf", JSONArray(s.hourlyFail))
    }

    private fun fromJson(id: Long, obj: JSONObject): ProfileQualityStats {
        fun readHours(name: String): List<Int> {
            val arr = obj.optJSONArray(name)
            return List(24) { idx -> arr?.optInt(idx, 0)?.coerceAtLeast(0) ?: 0 }
        }
        return ProfileQualityStats(
            profileId = id,
            checksTotal = obj.optInt("ct", 0),
            checksPassed = obj.optInt("cp", 0),
            consecutiveFailures = obj.optInt("cf", 0),
            ewmaRttMs = obj.optInt("er", 0),
            lastRttMs = obj.optInt("lr", 0),
            bestRttMs = obj.optInt("br", 0),
            lastSpreadMs = obj.optInt("ls", 0),
            lastTcpMs = obj.optInt("lt", 0),
            lastCheckAtMs = obj.optLong("lca", 0L),
            lastSuccessAtMs = obj.optLong("lsa", 0L),
            lastFailureAtMs = obj.optLong("lfa", 0L),
            lastFailureCategory = obj.optString("lfc", "").ifBlank { null },
            sessionCount = obj.optInt("sc", 0),
            totalConnectedMs = obj.optLong("tcm", 0L),
            longestUptimeMs = obj.optLong("lum", 0L),
            lastConnectedAtMs = obj.optLong("lcna", 0L),
            dropCount = obj.optInt("dc", 0),
            lastDropAtMs = obj.optLong("lda", 0L),
            ewmaRxBps = obj.optLong("erx", 0L),
            ewmaTxBps = obj.optLong("etx", 0L),
            peakRxBps = obj.optLong("prx", 0L),
            peakTxBps = obj.optLong("ptx", 0L),
            totalRxBytes = obj.optLong("trx", 0L),
            totalTxBytes = obj.optLong("ttx", 0L),
            hourlyOk = readHours("ho"),
            hourlyFail = readHours("hf"),
        )
    }
}
