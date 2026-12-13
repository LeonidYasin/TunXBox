package io.nekohasekai.sagernet.ui.tv

import io.nekohasekai.sagernet.database.ProxyEntity

/**
 * Pure JVM filtering and preset selection for VPN profile catalogs and TV auto-failover.
 * Separates informational subscription banners ("Осталось трафика", "Белые списки ниже")
 * from genuine connectable proxy nodes and picks best/working/AI-verified subsets.
 */
data class FailoverCandidateInfo(
    val id: Long,
    val name: String,
    val serverAddress: String = "",
    val pingMs: Int = 0,
    val status: Int = 0,
    val groupId: Long = 0L,
)

fun ProxyEntity.toFailoverCandidateInfo(): FailoverCandidateInfo = FailoverCandidateInfo(
    id = id,
    name = displayName().orEmpty(),
    serverAddress = runCatching { requireBean().serverAddress }.getOrDefault(""),
    pingMs = ping,
    status = status,
    groupId = groupId,
)

object ProfileCatalogPolicy {

    private val noticeSymbols = listOf("❗️", "❗", "⚠", "📢", "ℹ")
    private val noticePrefixes = listOf("---", "===", "***", "▼", "⬇", "⬆")
    private val noticeKeywords = listOf(
        "осталось трафика",
        "трафика:",
        "трафик:",
        "traffic left",
        "remaining traffic",
        "data left",
        "белые списки ниже",
        "белый список ниже",
        "whitelist below",
        "whitelists below",
        "подписка:",
        "истекает",
        "expire",
        "obnovit",
        "обновить подписку",
        "update subscription",
        "инструкция",
        "поддержка",
        "support:",
        "telegram:",
        "канал:",
        "channel:",
        "https://",
        "http://",
    )
    private val dummyHosts = setOf("0.0.0.0", "example.com", "example.org", "invalid")

    /**
     * Returns true when [name] or [serverAddress] identifies a subscription info/banner row
     * rather than an actual proxy server (e.g. "🇨🇾❗️Осталось трафика: 48.69 GiB").
     */
    fun isServiceNoticeProfile(name: String?, serverAddress: String? = null): Boolean {
        val rawName = name?.trim().orEmpty()
        val host = serverAddress?.trim()?.lowercase().orEmpty()
        if (host in dummyHosts) return true
        if (rawName.isEmpty()) return false
        if (noticeSymbols.any { rawName.contains(it) }) return true
        if (noticePrefixes.any { rawName.startsWith(it) }) return true
        val lower = rawName.lowercase()
        if (noticeKeywords.any { lower.contains(it) }) return true
        if (lower.startsWith("@")) return true
        return false
    }

    fun isEligibleFailoverCandidate(candidate: FailoverCandidateInfo): Boolean =
        candidate.id > 0L && !isServiceNoticeProfile(candidate.name, candidate.serverAddress)

    fun isEligibleFailoverProfile(candidate: FailoverCandidateInfo): Boolean =
        isEligibleFailoverCandidate(candidate)

    fun isEligibleFailoverProfile(entity: ProxyEntity): Boolean =
        isEligibleFailoverCandidate(entity.toFailoverCandidateInfo())

    fun isAiHintedName(name: String?): Boolean {
        val lower = name?.lowercase().orEmpty()
        return lower.contains("gemini") || lower.contains("gpt") || lower.contains("claude") || lower.contains("ai")
    }
}

object AutoFailoverPresetPolicy {
    const val DEFAULT_BEST_LIMIT = 12

    fun partitionEligible(candidates: List<FailoverCandidateInfo>): Pair<List<FailoverCandidateInfo>, Int> {
        val eligible = candidates.filter { ProfileCatalogPolicy.isEligibleFailoverCandidate(it) }
        val hiddenCount = (candidates.size - eligible.size).coerceAtLeast(0)
        return eligible to hiddenCount
    }

    fun sortCandidates(
        candidates: List<FailoverCandidateInfo>,
        statsById: Map<Long, ProfileQualityStats>,
        nowMs: Long = 0L,
    ): List<FailoverCandidateInfo> = TvProfileQualityScorer.sort(
        items = candidates,
        idOf = { it.id },
        pingOf = { it.pingMs },
        statusOf = { it.status },
        statsById = statsById,
        nowMs = nowMs,
    )

    /**
     * Picks up to [limit] best non-failing real profiles sorted by quality + speed.
     * Excludes service notices and dead Tier-0 profiles unless no healthy/untested node exists.
     */
    fun pickBestFastIds(
        candidates: List<FailoverCandidateInfo>,
        statsById: Map<Long, ProfileQualityStats>,
        nowMs: Long = System.currentTimeMillis(),
        limit: Int = DEFAULT_BEST_LIMIT,
    ): List<Long> {
        val eligible = candidates.filter { ProfileCatalogPolicy.isEligibleFailoverCandidate(it) }
        if (eligible.isEmpty()) return emptyList()
        val sorted = sortCandidates(eligible, statsById, nowMs)
        val working = sorted.filter { TvProfileQualityScorer.tier(statsById[it.id], it.status) == 2 }
        val nonFailing = sorted.filter { TvProfileQualityScorer.tier(statsById[it.id], it.status) >= 1 }
        val pool = when {
            working.size >= 3 -> working
            nonFailing.isNotEmpty() -> nonFailing
            else -> sorted
        }
        return pool.take(limit.coerceAtLeast(1)).map { it.id }
    }

    /**
     * Picks all eligible non-failing profiles (working first, then untested),
     * excluding service banners and broken Tier-0 nodes.
     */
    fun pickAllWorkingIds(
        candidates: List<FailoverCandidateInfo>,
        statsById: Map<Long, ProfileQualityStats>,
        nowMs: Long = System.currentTimeMillis(),
    ): List<Long> {
        val eligible = candidates.filter { ProfileCatalogPolicy.isEligibleFailoverCandidate(it) }
        if (eligible.isEmpty()) return emptyList()
        val sorted = sortCandidates(eligible, statsById, nowMs)
        val nonFailing = sorted.filter { TvProfileQualityScorer.tier(statsById[it.id], it.status) >= 1 }
        return (if (nonFailing.isNotEmpty()) nonFailing else sorted).map { it.id }
    }

    /**
     * Picks only profiles with live-verified AI support (Gemini required by default; nodes
     * supporting Gemini + ChatGPT + Claude rank highest, followed by quality/speed).
     */
    fun pickAiVerifiedIds(
        candidates: List<FailoverCandidateInfo>,
        aiReports: Map<Long, AiCapabilityReport>,
        statsById: Map<Long, ProfileQualityStats>,
        requireAllAi: Boolean = false,
        nowMs: Long = System.currentTimeMillis(),
    ): List<Long> {
        val eligible = candidates.filter { ProfileCatalogPolicy.isEligibleFailoverCandidate(it) }
        if (eligible.isEmpty()) return emptyList()
        val matching = eligible.filter { c ->
            val r = aiReports[c.id] ?: return@filter false
            if (requireAllAi) r.geminiOk && r.openaiOk && r.claudeOk else r.geminiOk || r.supportsAnyAi
        }
        if (matching.isEmpty()) return emptyList()
        return matching.sortedWith(
            compareByDescending<FailoverCandidateInfo> { aiReports[it.id]?.geminiOk == true }
                .thenByDescending { aiReports[it.id]?.aiSupportCount() ?: 0 }
                .thenByDescending { TvProfileQualityScorer.tier(statsById[it.id], it.status) }
                .thenByDescending { TvProfileQualityScorer.score(statsById[it.id], it.pingMs, it.status, nowMs) },
        ).map { it.id }
    }
}
