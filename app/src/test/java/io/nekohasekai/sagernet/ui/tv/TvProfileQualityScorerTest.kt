package io.nekohasekai.sagernet.ui.tv

import org.junit.Assert.*
import org.junit.Test

class TvProfileQualityScorerTest {

    @Test
    fun workingProfileStrictlyOutranksUntestedWhichOutranksFailing() {
        val working = ProfileQualityStats(profileId = 1L, checksTotal = 4, checksPassed = 4, ewmaRttMs = 180)
        val untested = null
        val failing = ProfileQualityStats(profileId = 3L, checksTotal = 5, checksPassed = 4, consecutiveFailures = 1, ewmaRttMs = 40)

        val sorted = TvProfileQualityScorer.sort(
            items = listOf(3L, 2L, 1L),
            idOf = { it },
            pingOf = { 0 },
            statusOf = { 0 },
            statsById = mapOf(1L to working, 3L to failing),
        )
        assertEquals(listOf(1L, 2L, 3L), sorted)
        assertEquals(2, TvProfileQualityScorer.tier(working, 0))
        assertEquals(1, TvProfileQualityScorer.tier(untested, 0))
        assertEquals(0, TvProfileQualityScorer.tier(failing, 0))
    }

    @Test
    fun highReliabilityOutranksFastButFlakyNode() {
        val solid = ProfileQualityStats(profileId = 1L, checksTotal = 10, checksPassed = 10, ewmaRttMs = 140, dropCount = 0, sessionCount = 3, totalConnectedMs = 7_200_000L)
        val flaky = ProfileQualityStats(profileId = 2L, checksTotal = 10, checksPassed = 5, ewmaRttMs = 15, dropCount = 4, sessionCount = 4, totalConnectedMs = 600_000L)

        assertTrue(
            TvProfileQualityScorer.score(solid) > TvProfileQualityScorer.score(flaky)
        )
    }

    @Test
    fun higherRealThroughputImprovesRankBetweenEquallyReliableProfiles() {
        val slow = ProfileQualityStats(profileId = 1L, checksTotal = 5, checksPassed = 5, ewmaRttMs = 90, ewmaRxBps = 250_000L)
        val fast = ProfileQualityStats(profileId = 2L, checksTotal = 5, checksPassed = 5, ewmaRttMs = 95, ewmaRxBps = 6_000_000L)

        assertTrue(TvProfileQualityScorer.score(fast) > TvProfileQualityScorer.score(slow))
    }

    @Test
    fun telemetryAccumulatesHoursDropsAndBandwidthAccurately() {
        var stats = ProfileQualityStats(profileId = 9L)
            .withSessionStart(1_000L)
            .withProbe(available = true, latencyMs = 120, spreadMs = 15, tcpMs = 40, failureCategory = null, hourOfDay = 21, nowMs = 2_000L)
            .withProbe(available = true, latencyMs = 100, spreadMs = 10, tcpMs = 40, failureCategory = null, hourOfDay = 21, nowMs = 12_000L)
            .withSessionUptime(deltaConnectedMs = 3_600_000L, currentStretchMs = 3_600_000L)
            .withBandwidth(rxRateBps = 5_000_000L, txRateBps = 1_000_000L, deltaRxBytes = 10_000_000L, deltaTxBytes = 2_000_000L)
            .withDrop(nowMs = 3_620_000L)

        assertEquals(1, stats.sessionCount)
        assertEquals(2, stats.checksPassed)
        assertEquals(1, stats.dropCount)
        assertEquals(3_600_000L, stats.totalConnectedMs)
        assertEquals(5_000_000L, stats.peakRxBps)
        assertEquals(listOf(21), TvProfileQualityScorer.bestHours(stats))

        // Recovery clears consecutive failures without losing drop count
        stats = stats.withProbe(available = true, latencyMs = 90, spreadMs = 5, tcpMs = 35, failureCategory = null, hourOfDay = 22, nowMs = 3_640_000L)
        assertEquals(0, stats.consecutiveFailures)
        assertEquals(1, stats.dropCount)
    }
}
