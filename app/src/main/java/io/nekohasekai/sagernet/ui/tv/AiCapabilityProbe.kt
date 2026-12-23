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

data class AiCapabilityReport(
    val profileId: Long,
    val countryCode: String = "",
    val geminiOk: Boolean = false,
    val openaiOk: Boolean = false,
    val claudeOk: Boolean = false,
    val checkedAtMs: Long = 0L,
    val latencyMs: Int = 0,
) {
    val supportsAnyAi: Boolean get() = geminiOk || openaiOk || claudeOk

    fun aiSupportCount(): Int =
        (if (geminiOk) 1 else 0) + (if (openaiOk) 1 else 0) + (if (claudeOk) 1 else 0)

    fun isFresh(nowMs: Long = System.currentTimeMillis(), ttlMs: Long = DEFAULT_TTL_MS): Boolean =
        checkedAtMs > 0L && nowMs >= checkedAtMs && (nowMs - checkedAtMs) <= ttlMs

    fun shortBadge(): String {
        val parts = buildList {
            if (geminiOk) add("Gemini")
            if (openaiOk) add("GPT")
            if (claudeOk) add("Claude")
        }
        return when {
            parts.isNotEmpty() -> {
                val cc = countryCode.takeIf { it.isNotEmpty() }?.let { " $it" } ?: ""
                "ИИ:${parts.joinToString("+")}$cc"
            }
            countryCode in AiCapabilityPolicy.AI_BLOCKED_COUNTRIES -> "ИИ: блок ($countryCode)"
            checkedAtMs > 0L -> "ИИ: нет"
            else -> ""
        }
    }

    fun toJson(): JSONObject = JSONObject()
        .put("profileId", profileId)
        .put("countryCode", countryCode)
        .put("geminiOk", geminiOk)
        .put("openaiOk", openaiOk)
        .put("claudeOk", claudeOk)
        .put("checkedAtMs", checkedAtMs)
        .put("latencyMs", latencyMs)

    companion object {
        const val DEFAULT_TTL_MS = 12L * 3600L * 1000L

        fun fromJson(profileId: Long, obj: JSONObject): AiCapabilityReport = AiCapabilityReport(
            profileId = obj.optLong("profileId", profileId),
            countryCode = obj.optString("countryCode", "").trim().uppercase(),
            geminiOk = obj.optBoolean("geminiOk", false),
            openaiOk = obj.optBoolean("openaiOk", false),
            claudeOk = obj.optBoolean("claudeOk", false),
            checkedAtMs = obj.optLong("checkedAtMs", 0L),
            latencyMs = obj.optInt("latencyMs", 0),
        )
    }
}

/**
 * Pure JVM evaluation rules for genuine AI service reachability over an isolated proxy exit.
 */
object AiCapabilityPolicy {
    const val TRACE_URL = "https://1.1.1.1/cdn-cgi/trace"
    const val GEMINI_URL = "https://gemini.google.com/app"
    const val OPENAI_URL = "https://api.openai.com/v1/models"
    const val CLAUDE_URL = "https://api.anthropic.com/v1/models"

    val AI_BLOCKED_COUNTRIES = setOf("RU", "BY", "CN", "HK", "MO", "IR", "KP", "SY", "CU")

    fun parseTraceCountry(traceBody: String?): String {
        if (traceBody.isNullOrBlank()) return ""
        return traceBody
            .lineSequence()
            .firstOrNull { it.startsWith("loc=") }
            ?.substringAfter("loc=")
            ?.trim()
            ?.uppercase()
            ?.takeIf { it.length == 2 && it.all(Char::isLetter) }
            .orEmpty()
    }

    fun evaluateGeminiProbe(
        statusCode: Int,
        locationHeader: String?,
        body: String?,
        countryCode: String,
    ): Boolean {
        val cc = countryCode.trim().uppercase()
        if (cc.isEmpty() || cc in AI_BLOCKED_COUNTRIES) return false
        if (statusCode !in 200..399) return false
        val loc = locationHeader?.lowercase().orEmpty()
        val text = body?.lowercase().orEmpty()
        val blockedMarkers = listOf(
            "isn't currently supported",
            "not available in your country",
            "/unsupported",
            "unsupported_country",
            "sorry/",
        )
        if (blockedMarkers.any { loc.contains(it) || text.contains(it) }) return false
        return true
    }

    fun evaluateOpenAiProbe(
        statusCode: Int,
        body: String?,
        countryCode: String,
    ): Boolean {
        val cc = countryCode.trim().uppercase()
        if (cc in AI_BLOCKED_COUNTRIES) return false
        val text = body?.lowercase().orEmpty()
        if (statusCode == 403 || text.contains("unsupported_country") || text.contains("not supported")) {
            return false
        }
        return statusCode == 200 || statusCode == 401
    }

    fun evaluateAnthropicProbe(
        statusCode: Int,
        body: String?,
        countryCode: String,
    ): Boolean {
        val cc = countryCode.trim().uppercase()
        if (cc in AI_BLOCKED_COUNTRIES) return false
        val text = body?.lowercase().orEmpty()
        if (statusCode == 403 || text.contains("forbidden") || text.contains("not allowed") || text.contains("unavailable")) {
            return false
        }
        return statusCode == 200 || statusCode == 401
    }

    fun orderForProbe(
        candidates: List<FailoverCandidateInfo>,
        statsById: Map<Long, ProfileQualityStats>,
        nowMs: Long = System.currentTimeMillis(),
    ): List<FailoverCandidateInfo> {
        val eligible = candidates.filter { candidate ->
            if (!ProfileCatalogPolicy.isEligibleFailoverCandidate(candidate)) return@filter false
            val st = statsById[candidate.id]
            // Skip clearly dead servers so scanning completes quickly on large subscriptions.
            val clearlyDead = candidate.status in 2..3 && st != null && st.checksTotal > 0 && st.checksPassed == 0
            !clearlyDead
        }
        return eligible.sortedWith(
            compareByDescending<FailoverCandidateInfo> { TvProfileQualityScorer.tier(statsById[it.id], it.status) >= 2 }
                .thenByDescending { ProfileCatalogPolicy.isAiHintedName(it.name) }
                .thenByDescending { TvProfileQualityScorer.tier(statsById[it.id], it.status) }
                .thenByDescending { TvProfileQualityScorer.score(statsById[it.id], it.pingMs, it.status, nowMs) },
        )
    }
}

object AiCapabilityStore {
    private const val PREF_FILE = "tunxbox_ai_capability_v1"
    private const val KEY_REPORTS = "reports_json"
    private val lock = Any()

    fun readAll(context: Context): Map<Long, AiCapabilityReport> = synchronized(lock) {
        val prefs = (context.applicationContext ?: context).getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_REPORTS, null) ?: return emptyMap()
        val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return emptyMap()
        val out = LinkedHashMap<Long, AiCapabilityReport>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val id = k.toLongOrNull() ?: continue
            val item = obj.optJSONObject(k) ?: continue
            out[id] = AiCapabilityReport.fromJson(id, item)
        }
        out
    }

    fun save(context: Context, report: AiCapabilityReport) = synchronized(lock) {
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

data class AiProbeProgress(
    val completed: Int,
    val total: Int,
    val currentName: String,
    val verifiedAiCount: Int,
)

object AiCapabilityProbe {

    suspend fun probeProfile(context: Context, entity: ProxyEntity, timeoutMs: Int = 4500): AiCapabilityReport {
        val nowMs = System.currentTimeMillis()
        val traceJson = DiagnosticSandboxRunner.probeUrlsOverProfile(
            entity = entity,
            urls = listOf(AiCapabilityPolicy.TRACE_URL),
            timeoutMs = timeoutMs,
            maxReadBytes = 512,
            captureBodyPreview = 512,
        ).firstOrNull()

        if (traceJson == null || !traceJson.optBoolean("ok", false)) {
            ProfileQualityStore.recordProbeResult(entity.id, available = false, latencyMs = -1, nowMs = nowMs)
            val failed = AiCapabilityReport(profileId = entity.id, checkedAtMs = nowMs)
            AiCapabilityStore.save(context, failed)
            return failed
        }

        val traceLatency = traceJson.optInt("latencyMs", 0)
        val country = AiCapabilityPolicy.parseTraceCountry(traceJson.optString("bodyPreview", ""))
        if (country in AiCapabilityPolicy.AI_BLOCKED_COUNTRIES) {
            ProfileQualityStore.recordProbeResult(entity.id, available = true, latencyMs = traceLatency, nowMs = nowMs)
            val blocked = AiCapabilityReport(
                profileId = entity.id,
                countryCode = country,
                geminiOk = false,
                openaiOk = false,
                claudeOk = false,
                checkedAtMs = nowMs,
                latencyMs = traceLatency,
            )
            AiCapabilityStore.save(context, blocked)
            return blocked
        }

        val responses = DiagnosticSandboxRunner.probeUrlsOverProfile(
            entity = entity,
            urls = listOf(AiCapabilityPolicy.GEMINI_URL, AiCapabilityPolicy.OPENAI_URL, AiCapabilityPolicy.CLAUDE_URL),
            timeoutMs = timeoutMs,
            maxReadBytes = 1024,
            captureBodyPreview = 512,
        )
        val gemJson = responses.getOrNull(0)
        val oaiJson = responses.getOrNull(1)
        val cldJson = responses.getOrNull(2)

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

        ProfileQualityStore.recordProbeResult(entity.id, available = true, latencyMs = traceLatency, nowMs = nowMs)
        val report = AiCapabilityReport(
            profileId = entity.id,
            countryCode = country,
            geminiOk = geminiOk,
            openaiOk = openaiOk,
            claudeOk = claudeOk,
            checkedAtMs = nowMs,
            latencyMs = traceLatency,
        )
        AiCapabilityStore.save(context, report)
        return report
    }

    suspend fun probeCandidates(
        context: Context,
        entities: List<ProxyEntity>,
        forceRefresh: Boolean = false,
        maxToProbe: Int = 24,
        onProgress: ((AiProbeProgress) -> Unit)? = null,
    ): Map<Long, AiCapabilityReport> = withContext(Dispatchers.IO) {
        val nowMs = System.currentTimeMillis()
        val stats = ProfileQualityStore.readAll()
        val cached = AiCapabilityStore.readAll(context).toMutableMap()
        val orderedInfo = AiCapabilityPolicy.orderForProbe(
            candidates = entities.map { it.toFailoverCandidateInfo() },
            statsById = stats,
            nowMs = nowMs,
        ).take(maxToProbe.coerceAtLeast(1))
        val byId = entities.associateBy { it.id }
        val targets = orderedInfo.mapNotNull { info ->
            val entity = byId[info.id] ?: return@mapNotNull null
            val existing = cached[info.id]
            if (!forceRefresh && existing != null && existing.isFresh(nowMs)) null else entity
        }

        var verifiedCount = cached.values.count { it.geminiOk || it.supportsAnyAi }
        if (targets.isEmpty()) {
            return@withContext cached
        }

        targets.forEachIndexed { idx, entity ->
            currentCoroutineContext().ensureActive()
            onProgress?.invoke(
                AiProbeProgress(
                    completed = idx,
                    total = targets.size,
                    currentName = entity.displayName().orEmpty(),
                    verifiedAiCount = verifiedCount,
                ),
            )
            try {
                val report = probeProfile(context, entity)
                cached[entity.id] = report
                verifiedCount = cached.values.count { it.geminiOk || it.supportsAnyAi }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                // Skip transient probe errors without aborting remaining candidates.
            }
        }
        onProgress?.invoke(
            AiProbeProgress(
                completed = targets.size,
                total = targets.size,
                currentName = "",
                verifiedAiCount = verifiedCount,
            ),
        )
        cached
    }
}
