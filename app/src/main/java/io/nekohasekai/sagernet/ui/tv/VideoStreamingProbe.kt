package io.nekohasekai.sagernet.ui.tv

import android.content.Context
import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.ui.diagnostics.DiagnosticSandboxRunner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONObject

data class VideoQualityReport(
    val profileId: Long,
    val youtubeReachable: Boolean = false,
    val cdnBytesPerSecond: Long = 0L,
    val cdnLatencyMs: Int = 0,
    val checkedAtMs: Long = 0L,
) {
    val tierRank: Int
        get() = VideoStreamingPolicy.classifyTierRank(youtubeReachable, cdnBytesPerSecond)

    fun tierLabel(): String = VideoStreamingPolicy.tierLabel(youtubeReachable, cdnBytesPerSecond)

    fun isFresh(nowMs: Long = System.currentTimeMillis(), ttlMs: Long = DEFAULT_TTL_MS): Boolean =
        checkedAtMs > 0L && nowMs >= checkedAtMs && (nowMs - checkedAtMs) <= ttlMs

    fun shortBadge(): String {
        if (checkedAtMs <= 0L) return ""
        if (!youtubeReachable) return "YT: блок"
        val mbps = if (cdnBytesPerSecond > 0L) {
            String.format("%.1f Мбит/с", cdnBytesPerSecond * 8.0 / 1_000_000.0)
        } else {
            "${cdnLatencyMs}ms"
        }
        return "YT ${tierLabel()} ($mbps)"
    }

    fun toJson(): JSONObject = JSONObject()
        .put("profileId", profileId)
        .put("youtubeReachable", youtubeReachable)
        .put("cdnBytesPerSecond", cdnBytesPerSecond)
        .put("cdnLatencyMs", cdnLatencyMs)
        .put("checkedAtMs", checkedAtMs)

    companion object {
        const val DEFAULT_TTL_MS = 12L * 3600L * 1000L

        fun fromJson(profileId: Long, obj: JSONObject): VideoQualityReport = VideoQualityReport(
            profileId = obj.optLong("profileId", profileId),
            youtubeReachable = obj.optBoolean("youtubeReachable", false),
            cdnBytesPerSecond = obj.optLong("cdnBytesPerSecond", 0L),
            cdnLatencyMs = obj.optInt("cdnLatencyMs", 0),
            checkedAtMs = obj.optLong("checkedAtMs", 0L),
        )
    }
}

/**
 * Pure-JVM policy for real YouTube / GoogleVideo CDN capability and anti-240p throttling checks.
 */
object VideoStreamingPolicy {
    const val YOUTUBE_CHECK_URL = "https://www.youtube.com/generate_204"
    const val YOUTUBE_CDN_SPEED_URL = "https://i.ytimg.com/vi/aqz-KE-bpKQ/maxresdefault.jpg"

    const val THRESHOLD_4K_BPS = 1_500_000L      // 12 Mbps+
    const val THRESHOLD_1080P_BPS = 500_000L     // 4 Mbps+
    const val THRESHOLD_720P_BPS = 150_000L      // 1.2 Mbps+

    fun classifyTierRank(youtubeReachable: Boolean, cdnBytesPerSecond: Long): Int = when {
        !youtubeReachable -> 0
        cdnBytesPerSecond >= THRESHOLD_4K_BPS -> 4
        cdnBytesPerSecond >= THRESHOLD_1080P_BPS -> 3
        cdnBytesPerSecond >= THRESHOLD_720P_BPS -> 2
        else -> 1
    }

    fun tierLabel(youtubeReachable: Boolean, cdnBytesPerSecond: Long): String = when (classifyTierRank(youtubeReachable, cdnBytesPerSecond)) {
        4 -> "4K+"
        3 -> "1080p"
        2 -> "720p"
        1 -> "240p"
        else -> "blocked"
    }

    fun evaluateYoutubeReachable(statusCode: Int, okFlag: Boolean): Boolean =
        okFlag || statusCode in 200..399

    fun orderForVideoProbe(
        candidates: List<FailoverCandidateInfo>,
        statsById: Map<Long, ProfileQualityStats>,
        nowMs: Long = System.currentTimeMillis(),
    ): List<FailoverCandidateInfo> = candidates
        .filter { candidate ->
            if (!ProfileCatalogPolicy.isEligibleFailoverCandidate(candidate)) return@filter false
            val st = statsById[candidate.id]
            val clearlyDead = candidate.status in 2..3 && st != null && st.checksTotal > 0 && st.checksPassed == 0
            !clearlyDead
        }
        .sortedWith(
            compareByDescending<FailoverCandidateInfo> { TvProfileQualityScorer.tier(statsById[it.id], it.status) >= 2 }
                .thenByDescending { TvProfileQualityScorer.tier(statsById[it.id], it.status) }
                .thenByDescending { TvProfileQualityScorer.score(statsById[it.id], it.pingMs, it.status, nowMs) },
        )
}

object VideoStreamingStore {
    private const val PREF_FILE = "tunxbox_video_capability_v1"
    private const val KEY_REPORTS = "reports_json"
    private val lock = Any()

    fun readAll(context: Context): Map<Long, VideoQualityReport> = synchronized(lock) {
        val prefs = (context.applicationContext ?: context).getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_REPORTS, null) ?: return emptyMap()
        val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return emptyMap()
        val out = LinkedHashMap<Long, VideoQualityReport>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val id = k.toLongOrNull() ?: continue
            val item = obj.optJSONObject(k) ?: continue
            out[id] = VideoQualityReport.fromJson(id, item)
        }
        out
    }

    fun save(context: Context, report: VideoQualityReport) = synchronized(lock) {
        val current = readAll(context).toMutableMap()
        current[report.profileId] = report
        val root = JSONObject()
        current.entries.take(256).forEach { (id, r) -> root.put(id.toString(), r.toJson()) }
        (context.applicationContext ?: context)
            .getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_REPORTS, root.toString())
            .apply()
    }
}

data class VideoProbeProgress(
    val completed: Int,
    val total: Int,
    val currentName: String,
    val verified4kCount: Int,
)

data class TargetReachabilitySummary(
    val profileId: Long,
    val aiReport: AiCapabilityReport,
    val videoReport: VideoQualityReport,
    val timedOutOrError: Boolean,
)

object VideoStreamingProbe {

    suspend fun probeProfile(context: Context, entity: ProxyEntity, timeoutMs: Int = 4500): VideoQualityReport {
        val nowMs = System.currentTimeMillis()
        val results = DiagnosticSandboxRunner.probeUrlsOverProfile(
            entity = entity,
            urls = listOf(VideoStreamingPolicy.YOUTUBE_CHECK_URL, VideoStreamingPolicy.YOUTUBE_CDN_SPEED_URL),
            timeoutMs = timeoutMs,
            maxReadBytes = 256 * 1024,
            captureBodyPreview = 0,
        )
        val ytJson = results.getOrNull(0)
        val cdnJson = results.getOrNull(1)
        val ytOk = ytJson != null && VideoStreamingPolicy.evaluateYoutubeReachable(
            statusCode = ytJson.optInt("statusCode", 0),
            okFlag = ytJson.optBoolean("ok", false),
        )
        val cdnOk = cdnJson != null && cdnJson.optBoolean("ok", false)
        val cdnBps = cdnJson?.optLong("speedBps", 0L) ?: 0L
        val latency = ytJson?.optInt("latencyMs", 0)?.takeIf { it > 0 }
            ?: cdnJson?.optInt("latencyMs", 0)
            ?: 0

        if (ytOk || cdnOk) {
            ProfileQualityStore.recordProbeResult(entity.id, available = true, latencyMs = latency.coerceAtLeast(1), nowMs = nowMs)
            if (cdnBps > 0L) {
                ProfileQualityStore.recordBandwidth(entity.id, cdnBps, 0L, cdnJson?.optLong("bytesRead", 0L) ?: 0L, 0L)
            }
        } else {
            ProfileQualityStore.recordProbeResult(entity.id, available = false, latencyMs = -1, nowMs = nowMs)
        }

        val report = VideoQualityReport(
            profileId = entity.id,
            youtubeReachable = ytOk || cdnOk,
            cdnBytesPerSecond = cdnBps,
            cdnLatencyMs = latency,
            checkedAtMs = nowMs,
        )
        VideoStreamingStore.save(context, report)
        return report
    }

    suspend fun probeCandidates(
        context: Context,
        entities: List<ProxyEntity>,
        forceRefresh: Boolean = false,
        maxCandidates: Int = 20,
        onProgress: ((VideoProbeProgress) -> Unit)? = null,
    ): Map<Long, VideoQualityReport> = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext ?: context
        val cached = VideoStreamingStore.readAll(appContext).toMutableMap()
        val stats = ProfileQualityStore.readAll()
        val nowMs = System.currentTimeMillis()
        val ordered = VideoStreamingPolicy.orderForVideoProbe(
            candidates = entities.map { it.toFailoverCandidateInfo() },
            statsById = stats,
            nowMs = nowMs,
        ).take(maxCandidates)
        val byId = entities.associateBy { it.id }

        var fastCount = ordered.count { cached[it.id]?.takeIf { r -> r.isFresh(nowMs) }?.youtubeReachable == true }
        ordered.forEachIndexed { idx, info ->
            currentCoroutineContext().ensureActive()
            val entity = byId[info.id] ?: return@forEachIndexed
            val fresh = cached[info.id]?.takeIf { !forceRefresh && it.isFresh(nowMs) }
            onProgress?.invoke(VideoProbeProgress(idx, ordered.size, entity.displayName().orEmpty(), fastCount))
            if (fresh == null) {
                val measured = try {
                    probeProfile(appContext, entity)
                } catch (c: CancellationException) {
                    throw c
                } catch (_: Throwable) {
                    VideoQualityReport(profileId = entity.id, checkedAtMs = System.currentTimeMillis())
                }
                cached[entity.id] = measured
                if (measured.youtubeReachable && measured.tierRank >= 2) fastCount++
            }
            onProgress?.invoke(VideoProbeProgress(idx + 1, ordered.size, entity.displayName().orEmpty(), fastCount))
        }
        cached
    }

    /**
     * Single-profile 1-click audit over Trace + Gemini + OpenAI + Claude + YouTube + ytimg CDN
     * running sequentially inside ONE ephemeral isolated sing-box instance.
     */
    suspend fun probeAllTargetsForSingleProfile(
        context: Context,
        entity: ProxyEntity,
        timeoutMs: Int = 4500,
    ): TargetReachabilitySummary = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext ?: context
        val nowMs = System.currentTimeMillis()
        val urls = listOf(
            AiCapabilityPolicy.TRACE_URL,
            AiCapabilityPolicy.GEMINI_URL,
            AiCapabilityPolicy.OPENAI_URL,
            AiCapabilityPolicy.CLAUDE_URL,
            VideoStreamingPolicy.YOUTUBE_CHECK_URL,
            VideoStreamingPolicy.YOUTUBE_CDN_SPEED_URL,
        )
        val res = DiagnosticSandboxRunner.probeUrlsOverProfile(
            entity = entity,
            urls = urls,
            timeoutMs = timeoutMs,
            maxReadBytes = 256 * 1024,
            captureBodyPreview = 512,
        )
        val traceJson = res.getOrNull(0)
        val gemJson = res.getOrNull(1)
        val oaiJson = res.getOrNull(2)
        val cldJson = res.getOrNull(3)
        val ytJson = res.getOrNull(4)
        val cdnJson = res.getOrNull(5)

        val traceOk = traceJson?.optBoolean("ok", false) == true
        val country = AiCapabilityPolicy.parseTraceCountry(traceJson?.optString("bodyPreview", ""))
        val traceLatency = traceJson?.optInt("latencyMs", 0) ?: 0

        val geminiOk = gemJson != null && AiCapabilityPolicy.evaluateGeminiProbe(
            statusCode = gemJson.optInt("statusCode", 0),
            locationHeader = gemJson.optJSONObject("headers")?.optString("location"),
            body = gemJson.optString("bodyPreview", ""),
            countryCode = country,
        )
        val openaiOk = oaiJson != null && AiCapabilityPolicy.evaluateOpenAiProbe(
            statusCode = oaiJson.optInt("statusCode", 0),
            body = oaiJson.optString("bodyPreview", ""),
            countryCode = country,
        )
        val claudeOk = cldJson != null && AiCapabilityPolicy.evaluateAnthropicProbe(
            statusCode = cldJson.optInt("statusCode", 0),
            body = cldJson.optString("bodyPreview", ""),
            countryCode = country,
        )
        val aiReport = AiCapabilityReport(
            profileId = entity.id,
            countryCode = country,
            geminiOk = geminiOk,
            openaiOk = openaiOk,
            claudeOk = claudeOk,
            checkedAtMs = nowMs,
            latencyMs = traceLatency,
        )
        AiCapabilityStore.save(appContext, aiReport)

        val ytOk = ytJson != null && VideoStreamingPolicy.evaluateYoutubeReachable(
            statusCode = ytJson.optInt("statusCode", 0),
            okFlag = ytJson.optBoolean("ok", false),
        )
        val cdnOk = cdnJson != null && cdnJson.optBoolean("ok", false)
        val cdnBps = cdnJson?.optLong("speedBps", 0L) ?: 0L
        val ytLatency = ytJson?.optInt("latencyMs", 0)?.takeIf { it > 0 } ?: traceLatency
        val videoReport = VideoQualityReport(
            profileId = entity.id,
            youtubeReachable = ytOk || cdnOk,
            cdnBytesPerSecond = cdnBps,
            cdnLatencyMs = ytLatency,
            checkedAtMs = nowMs,
        )
        VideoStreamingStore.save(appContext, videoReport)

        val anyReachable = traceOk || ytOk || cdnOk
        ProfileQualityStore.recordProbeResult(
            profileId = entity.id,
            available = anyReachable,
            latencyMs = if (anyReachable) ytLatency.coerceAtLeast(1) else -1,
            nowMs = nowMs,
        )
        if (cdnBps > 0L) {
            ProfileQualityStore.recordBandwidth(entity.id, cdnBps, 0L, cdnJson?.optLong("bytesRead", 0L) ?: 0L, 0L)
        }

        TargetReachabilitySummary(
            profileId = entity.id,
            aiReport = aiReport,
            videoReport = videoReport,
            timedOutOrError = !anyReachable,
        )
    }
}
