package io.nekohasekai.sagernet.ui.tv

import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Pure accumulated quality telemetry for one proxy profile.
 * Populated exclusively from genuine bypass/monitor probes and real VPN sessions.
 */
data class ProfileQualityStats(
    val profileId: Long,
    val checksTotal: Int = 0,
    val checksPassed: Int = 0,
    val consecutiveFailures: Int = 0,
    val ewmaRttMs: Int = 0,
    val lastRttMs: Int = 0,
    val bestRttMs: Int = 0,
    val lastSpreadMs: Int = 0,
    val lastTcpMs: Int = 0,
    val lastCheckAtMs: Long = 0L,
    val lastSuccessAtMs: Long = 0L,
    val lastFailureAtMs: Long = 0L,
    val lastFailureCategory: String? = null,
    val sessionCount: Int = 0,
    val totalConnectedMs: Long = 0L,
    val longestUptimeMs: Long = 0L,
    val lastConnectedAtMs: Long = 0L,
    val dropCount: Int = 0,
    val lastDropAtMs: Long = 0L,
    val ewmaRxBps: Long = 0L,
    val ewmaTxBps: Long = 0L,
    val peakRxBps: Long = 0L,
    val peakTxBps: Long = 0L,
    val totalRxBytes: Long = 0L,
    val totalTxBytes: Long = 0L,
    val hourlyOk: List<Int> = List(24) { 0 },
    val hourlyFail: List<Int> = List(24) { 0 },
) {
    fun withProbe(
        available: Boolean,
        latencyMs: Int,
        spreadMs: Int?,
        tcpMs: Int?,
        failureCategory: String?,
        hourOfDay: Int,
        nowMs: Long,
    ): ProfileQualityStats {
        val hour = hourOfDay.coerceIn(0, 23)
        val okHours = hourlyOk.toMutableList()
        val failHours = hourlyFail.toMutableList()
        if (available) okHours[hour] = okHours[hour] + 1 else failHours[hour] = failHours[hour] + 1
        val nextEwma = if (available && latencyMs > 0) {
            if (ewmaRttMs <= 0) latencyMs else (ewmaRttMs * 0.4 + latencyMs * 0.6).roundToInt().coerceAtLeast(1)
        } else ewmaRttMs
        val nextBest = if (available && latencyMs > 0) {
            if (bestRttMs <= 0) latencyMs else minOf(bestRttMs, latencyMs)
        } else bestRttMs
        return copy(
            checksTotal = checksTotal + 1,
            checksPassed = checksPassed + if (available) 1 else 0,
            consecutiveFailures = if (available) 0 else consecutiveFailures + 1,
            ewmaRttMs = nextEwma,
            lastRttMs = if (available && latencyMs >= 0) latencyMs else lastRttMs,
            bestRttMs = nextBest,
            lastSpreadMs = spreadMs?.coerceAtLeast(0) ?: lastSpreadMs,
            lastTcpMs = tcpMs?.takeIf { it > 0 } ?: lastTcpMs,
            lastCheckAtMs = nowMs,
            lastSuccessAtMs = if (available) nowMs else lastSuccessAtMs,
            lastFailureAtMs = if (!available) nowMs else lastFailureAtMs,
            lastFailureCategory = if (available) null else (failureCategory ?: lastFailureCategory),
            hourlyOk = okHours,
            hourlyFail = failHours,
        )
    }

    fun withSessionStart(nowMs: Long): ProfileQualityStats = copy(
        sessionCount = sessionCount + 1,
        lastConnectedAtMs = nowMs,
    )

    fun withSessionUptime(deltaConnectedMs: Long, currentStretchMs: Long): ProfileQualityStats {
        val safeDelta = deltaConnectedMs.coerceAtLeast(0L)
        return copy(
            totalConnectedMs = totalConnectedMs + safeDelta,
            longestUptimeMs = maxOf(longestUptimeMs, currentStretchMs.coerceAtLeast(0L)),
        )
    }

    fun withBandwidth(
        rxRateBps: Long,
        txRateBps: Long,
        deltaRxBytes: Long,
        deltaTxBytes: Long,
    ): ProfileQualityStats {
        val nextEwmaRx = if (rxRateBps >= ACTIVE_RX_THRESHOLD_BPS) {
            if (ewmaRxBps <= 0L) rxRateBps else (ewmaRxBps * 0.65 + rxRateBps * 0.35).toLong()
        } else ewmaRxBps
        val nextEwmaTx = if (txRateBps >= ACTIVE_TX_THRESHOLD_BPS) {
            if (ewmaTxBps <= 0L) txRateBps else (ewmaTxBps * 0.65 + txRateBps * 0.35).toLong()
        } else ewmaTxBps
        return copy(
            ewmaRxBps = nextEwmaRx,
            ewmaTxBps = nextEwmaTx,
            peakRxBps = maxOf(peakRxBps, rxRateBps.coerceAtLeast(0L)),
            peakTxBps = maxOf(peakTxBps, txRateBps.coerceAtLeast(0L)),
            totalRxBytes = totalRxBytes + deltaRxBytes.coerceAtLeast(0L),
            totalTxBytes = totalTxBytes + deltaTxBytes.coerceAtLeast(0L),
        )
    }

    fun withDrop(nowMs: Long): ProfileQualityStats = copy(
        dropCount = dropCount + 1,
        consecutiveFailures = consecutiveFailures + 1,
        lastDropAtMs = nowMs,
        lastFailureAtMs = nowMs,
    )

    companion object {
        const val ACTIVE_RX_THRESHOLD_BPS = 8_192L
        const val ACTIVE_TX_THRESHOLD_BPS = 4_096L
    }
}

/**
 * Pure JVM quality ranker:
 * Tier 2 (verified working) > Tier 1 (untested) > Tier 0 (currently failing).
 * Inside Tier 2: Reliability & low drops (45%) + Latency & jitter (35%) + Real throughput speed (20%).
 */
object TvProfileQualityScorer {
    private const val STALE_MS = 7L * 86_400_000L

    fun tier(stats: ProfileQualityStats?, fallbackStatus: Int = 0): Int {
        if (stats != null) {
            if (stats.consecutiveFailures > 0 || fallbackStatus == 2 || fallbackStatus == 3) return 0
            if (stats.checksPassed > 0 || stats.totalConnectedMs > 0L || fallbackStatus == 1) return 2
            return 1
        }
        return when (fallbackStatus) {
            1 -> 2
            2, 3 -> 0
            else -> 1
        }
    }

    fun score(
        stats: ProfileQualityStats?,
        fallbackPingMs: Int = 0,
        fallbackStatus: Int = 0,
        nowMs: Long = 0L,
    ): Int {
        val total = stats?.checksTotal ?: if (fallbackStatus in 1..3) 1 else 0
        val passed = stats?.checksPassed ?: if (fallbackStatus == 1) 1 else 0
        if (total == 0 && (stats == null || stats.sessionCount == 0) && fallbackStatus == 0) {
            return 0
        }

        val smoothedPassRate = (passed + 1.5) / (total + 2.0)
        val passScore = (smoothedPassRate * smoothedPassRate) * 290.0

        val drops = stats?.dropCount ?: 0
        val connectedMs = stats?.totalConnectedMs ?: 0L
        val sessions = stats?.sessionCount ?: 0
        val dropDenom = maxOf(1.0, (connectedMs / 1_800_000.0) + sessions * 0.5)
        val stabilityFactor = 1.0 / (1.0 + drops.toDouble() / dropDenom)
        val stabilityScore = stabilityFactor * 110.0

        val uptimeHours = (connectedMs / 3_600_000.0) + ((stats?.longestUptimeMs ?: 0L) / 7_200_000.0)
        val uptimeScore = 40.0 * minOf(1.0, ln(1.0 + uptimeHours * 2.0) / ln(1.0 + 24.0))

        val effectiveRtt = when {
            stats != null && stats.ewmaRttMs > 0 -> stats.ewmaRttMs
            stats != null && stats.lastRttMs > 0 -> stats.lastRttMs
            fallbackPingMs > 0 -> fallbackPingMs
            else -> 0
        }
        val latencyScore = if (effectiveRtt > 0) 250.0 / (1.0 + (effectiveRtt / 180.0).pow(1.6)) else 110.0
        val spread = stats?.lastSpreadMs ?: 0
        val jitterScore = if (effectiveRtt > 0) 60.0 / (1.0 + (spread / 70.0)) else 30.0

        val ewmaRx = stats?.ewmaRxBps ?: 0L
        val effectiveRxBps = if (ewmaRx > 0L) ewmaRx else (stats?.peakRxBps ?: 0L) / 2L
        val speedScore = if (effectiveRxBps > 0L) {
            val mbps = effectiveRxBps * 8.0 / 1_000_000.0
            20.0 + 230.0 * minOf(1.0, log10(1.0 + mbps * 2.5) / log10(1.0 + 80.0))
        } else {
            30.0
        }

        var raw = passScore + stabilityScore + uptimeScore + latencyScore + jitterScore + speedScore
        val failures = stats?.consecutiveFailures ?: if (fallbackStatus in 2..3) 1 else 0
        if (failures > 0) {
            raw /= (1.0 + failures)
        }
        if (drops >= 10) {
            raw *= 0.85
        }
        if (nowMs > 0L && stats != null && stats.lastCheckAtMs > 0L && (nowMs - stats.lastCheckAtMs) > STALE_MS) {
            raw *= 0.85
        }
        return raw.roundToInt().coerceIn(0, 1000)
    }

    fun <T> sort(
        items: List<T>,
        idOf: (T) -> Long,
        pingOf: (T) -> Int,
        statusOf: (T) -> Int,
        statsById: Map<Long, ProfileQualityStats>,
        nowMs: Long = 0L,
    ): List<T> = items.sortedWith(
        compareByDescending<T> { tier(statsById[idOf(it)], statusOf(it)) }
            .thenByDescending { score(statsById[idOf(it)], pingOf(it), statusOf(it), nowMs) }
    )

    fun bestHours(stats: ProfileQualityStats, limit: Int = 3): List<Int> =
        (0..23).filter { h ->
            val ok = stats.hourlyOk.getOrElse(h) { 0 }
            val fail = stats.hourlyFail.getOrElse(h) { 0 }
            ok > 0 && ok * 2 >= fail
        }.sortedWith(
            compareByDescending<Int> { stats.hourlyOk[it] - stats.hourlyFail[it] }
                .thenByDescending { stats.hourlyOk[it] }
        ).take(limit)
}
