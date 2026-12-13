package io.nekohasekai.sagernet.ui.tv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProfileCatalogAndAiPolicyTest {

    @Test
    fun filtersSubscriptionServiceBannersAndDummyHosts() {
        assertTrue(ProfileCatalogPolicy.isServiceNoticeProfile("🇨🇾❗️Осталось трафика: 48.69 GiB"))
        assertTrue(ProfileCatalogPolicy.isServiceNoticeProfile("🇨🇾❗️Белые списки ниже"))
        assertTrue(ProfileCatalogPolicy.isServiceNoticeProfile("Traffic left: 10 GB"))
        assertTrue(ProfileCatalogPolicy.isServiceNoticeProfile("⚠️ Обновить подписку"))
        assertTrue(ProfileCatalogPolicy.isServiceNoticeProfile("Node", "0.0.0.0"))
        assertTrue(ProfileCatalogPolicy.isServiceNoticeProfile("Node", "example.com"))

        assertFalse(ProfileCatalogPolicy.isServiceNoticeProfile("🇹🇷 Турция"))
        assertFalse(ProfileCatalogPolicy.isServiceNoticeProfile("🇦🇹 Австрия (Gemini)"))
        assertFalse(ProfileCatalogPolicy.isServiceNoticeProfile("ByeDPI", "127.0.0.1"))
    }

    @Test
    fun fastLowPingHealthyNodeOutranksHighCheckCountUltraSlowHighPingNode() {
        val now = 1_750_000_000_000L
        val slowJapan = ProfileQualityStats(
            profileId = 116L,
            checksTotal = 2804,
            checksPassed = 2758,
            ewmaRttMs = 401,
            ewmaRxBps = 36_903L,
            totalConnectedMs = 36_000_000L,
            sessionCount = 20,
            dropCount = 3,
            lastCheckAtMs = now,
            lastSuccessAtMs = now,
        )
        val fastPoland = ProfileQualityStats(
            profileId = 171L,
            checksTotal = 141,
            checksPassed = 130,
            ewmaRttMs = 115,
            ewmaRxBps = 1_351_257L,
            totalConnectedMs = 3_600_000L,
            sessionCount = 5,
            dropCount = 2,
            lastCheckAtMs = now,
            lastSuccessAtMs = now,
        )
        val fastScore = TvProfileQualityScorer.score(fastPoland, 115, 1, now)
        val slowScore = TvProfileQualityScorer.score(slowJapan, 401, 1, now)
        assertTrue("Expected fast Poland ($fastScore) > slow high-ping Japan ($slowScore)", fastScore > slowScore)
    }

    @Test
    fun bestAndWorkingPresetsExcludeNoticesAndDeadProfiles() {
        val now = 1_750_000_000_000L
        val candidates = listOf(
            FailoverCandidateInfo(125L, "🇨🇾❗️Белые списки ниже", status = 2),
            FailoverCandidateInfo(184L, "🇨🇾❗️Осталось трафика: 48.69 GiB", status = 2),
            FailoverCandidateInfo(102L, "🇳🇱 Нидерланды", status = 2),
            FailoverCandidateInfo(72L, "🇹🇷 Турция", pingMs = 140, status = 1),
            FailoverCandidateInfo(104L, "🇦🇹 Австрия (Gemini)", pingMs = 110, status = 1),
            FailoverCandidateInfo(171L, "🇵🇱 Белый список 8a", pingMs = 95, status = 1),
            FailoverCandidateInfo(116L, "🇯🇵 Япония", pingMs = 401, status = 1),
        )
        val stats = mapOf(
            72L to ProfileQualityStats(72L, checksTotal = 50, checksPassed = 49, ewmaRttMs = 140, ewmaRxBps = 820_000L),
            104L to ProfileQualityStats(104L, checksTotal = 40, checksPassed = 39, ewmaRttMs = 110, ewmaRxBps = 610_000L),
            171L to ProfileQualityStats(171L, checksTotal = 40, checksPassed = 39, ewmaRttMs = 95, ewmaRxBps = 1_350_000L),
            116L to ProfileQualityStats(116L, checksTotal = 200, checksPassed = 198, ewmaRttMs = 401, ewmaRxBps = 36_000L),
            102L to ProfileQualityStats(102L, checksTotal = 20, checksPassed = 0, consecutiveFailures = 20),
        )

        val (eligible, hidden) = AutoFailoverPresetPolicy.partitionEligible(candidates)
        assertEquals(2, hidden)
        assertFalse(eligible.any { it.id in setOf(125L, 184L) })

        val best = AutoFailoverPresetPolicy.pickBestFastIds(candidates, stats, nowMs = now, limit = 3)
        assertEquals(3, best.size)
        assertFalse(best.any { it in setOf(125L, 184L, 102L) })
        assertEquals(171L, best.first())

        val working = AutoFailoverPresetPolicy.pickAllWorkingIds(candidates, stats, nowMs = now)
        assertFalse(working.any { it in setOf(125L, 184L, 102L) })
        assertEquals(4, working.size)
    }

    @Test
    fun aiCapabilityPolicyParsesCountryAndEvaluatesRealProbesAccurately() {
        val traceAt = "fl=114f226\nh=1.1.1.1\nip=67.159.11.42\nloc=at\ntls=TLSv1.3\n"
        val traceRu = "fl=903f83\nh=1.1.1.1\nip=31.76.230.16\nloc=RU\ntls=TLSv1.3\n"
        assertEquals("AT", AiCapabilityPolicy.parseTraceCountry(traceAt))
        assertEquals("RU", AiCapabilityPolicy.parseTraceCountry(traceRu))

        assertTrue(AiCapabilityPolicy.evaluateOpenAiProbe(401, """{"error":{"type":"invalid_request_error"}}""", "AT"))
        assertFalse(AiCapabilityPolicy.evaluateOpenAiProbe(403, """{"error":{"code":"unsupported_country_region_territory"}}""", "RU"))
        assertFalse(AiCapabilityPolicy.evaluateOpenAiProbe(401, """{}""", "RU"))

        assertTrue(AiCapabilityPolicy.evaluateAnthropicProbe(401, """{"error":{"type":"authentication_error"}}""", "TR"))
        assertFalse(AiCapabilityPolicy.evaluateAnthropicProbe(403, """{"error":{"type":"forbidden"}}""", "RU"))

        assertTrue(AiCapabilityPolicy.evaluateGeminiProbe(200, null, "<!doctype html><html><head><base href=\"https://gemini.google.com/\">", "AT"))
        assertFalse(AiCapabilityPolicy.evaluateGeminiProbe(200, null, "Gemini isn't currently supported in your country", "AT"))
        assertFalse(AiCapabilityPolicy.evaluateGeminiProbe(200, null, "<!doctype html>", "RU"))
    }

    @Test
    fun pickAiVerifiedIdsPrioritizesFullAiAndQualityOrder() {
        val now = 1_750_000_000_000L
        val candidates = listOf(
            FailoverCandidateInfo(184L, "🇨🇾❗️Осталось трафика: 48.69 GiB", status = 1),
            FailoverCandidateInfo(119L, "🇷🇺 Россия 2", pingMs = 84, status = 1),
            FailoverCandidateInfo(125L, "🇫🇷 Франция (Gemini)", pingMs = 97, status = 1),
            FailoverCandidateInfo(104L, "🇦🇹 Австрия (Gemini)", pingMs = 110, status = 1),
            FailoverCandidateInfo(72L, "🇹🇷 Турция", pingMs = 140, status = 1),
        )
        val reports = mapOf(
            184L to AiCapabilityReport(184L, "CY", geminiOk = true, openaiOk = true, claudeOk = true, checkedAtMs = now),
            119L to AiCapabilityReport(119L, "RU", geminiOk = false, openaiOk = false, claudeOk = false, checkedAtMs = now),
            125L to AiCapabilityReport(125L, "FR", geminiOk = true, openaiOk = false, claudeOk = true, checkedAtMs = now),
            104L to AiCapabilityReport(104L, "AT", geminiOk = true, openaiOk = true, claudeOk = true, checkedAtMs = now),
            72L to AiCapabilityReport(72L, "TR", geminiOk = true, openaiOk = true, claudeOk = true, checkedAtMs = now),
        )
        val stats = mapOf(
            104L to ProfileQualityStats(104L, checksTotal = 50, checksPassed = 50, ewmaRttMs = 110, ewmaRxBps = 900_000L),
            72L to ProfileQualityStats(72L, checksTotal = 50, checksPassed = 50, ewmaRttMs = 140, ewmaRxBps = 820_000L),
            125L to ProfileQualityStats(125L, checksTotal = 50, checksPassed = 50, ewmaRttMs = 97, ewmaRxBps = 1_100_000L),
        )

        val aiIds = AutoFailoverPresetPolicy.pickAiVerifiedIds(candidates, reports, stats, nowMs = now)
        assertEquals(listOf(104L, 72L, 125L), aiIds)
        assertFalse(184L in aiIds)
        assertFalse(119L in aiIds)
    }

    @Test
    fun videoStreamingPolicyAndYouTube4kRankingDistinguishes4kFrom240p() {
        val now = 1_750_000_000_000L
        assertEquals("4K+", VideoStreamingPolicy.tierLabel(true, 2_000_000L))
        assertEquals("1080p", VideoStreamingPolicy.tierLabel(true, 700_000L))
        assertEquals("720p", VideoStreamingPolicy.tierLabel(true, 200_000L))
        assertEquals("240p", VideoStreamingPolicy.tierLabel(true, 45_000L))
        assertEquals("blocked", VideoStreamingPolicy.tierLabel(false, 2_000_000L))

        val candidates = listOf(
            FailoverCandidateInfo(184L, "🇨🇾❗️Осталось трафика: 48.69 GiB", status = 1),
            FailoverCandidateInfo(116L, "🇯🇵 Япония (throttled 240p)", pingMs = 55, status = 1),
            FailoverCandidateInfo(171L, "🇵🇱 4K Fast", pingMs = 115, status = 1),
            FailoverCandidateInfo(68L, "🇪🇬 1080p", pingMs = 120, status = 1),
            FailoverCandidateInfo(99L, "🇩🇪 Blocked YT", pingMs = 40, status = 1),
        )
        val ytReports = mapOf(
            184L to VideoQualityReport(184L, youtubeReachable = true, cdnBytesPerSecond = 5_000_000L, checkedAtMs = now),
            116L to VideoQualityReport(116L, youtubeReachable = true, cdnBytesPerSecond = 40_000L, checkedAtMs = now),
            171L to VideoQualityReport(171L, youtubeReachable = true, cdnBytesPerSecond = 2_400_000L, checkedAtMs = now),
            68L to VideoQualityReport(68L, youtubeReachable = true, cdnBytesPerSecond = 900_000L, checkedAtMs = now),
            99L to VideoQualityReport(99L, youtubeReachable = false, cdnBytesPerSecond = 0L, checkedAtMs = now),
        )

        val picked = AutoFailoverPresetPolicy.pickYouTube4kIds(candidates, ytReports, emptyMap(), nowMs = now)
        assertEquals(listOf(171L, 68L, 116L), picked)
        assertFalse(184L in picked)
        assertFalse(99L in picked)
    }

    @Test
    fun subscriptionFailoverSyncMergesNewNodesAndPrunesDeletedOrBanners() {
        val synced = SubscriptionFailoverSyncPolicy.syncOrderAfterGroupUpdate(
            currentOrder = listOf(10L, 999L, 125L), // 999 deleted, 125 banner
            failoverEnabled = true,
            updatedGroupId = 2L,
            selectedGroupId = 2L,
            updatedGroupEligibleIds = listOf(10L, 11L, 12L),
            allEligibleIds = setOf(10L, 11L, 12L, 30L),
        )
        assertEquals(listOf(10L, 11L, 12L), synced)

        val untouchedOtherGroup = SubscriptionFailoverSyncPolicy.syncOrderAfterGroupUpdate(
            currentOrder = listOf(30L, 999L),
            failoverEnabled = false,
            updatedGroupId = 5L,
            selectedGroupId = 2L,
            updatedGroupEligibleIds = listOf(50L, 51L),
            allEligibleIds = setOf(30L, 50L, 51L),
        )
        assertEquals(listOf(30L), untouchedOtherGroup)
    }
}
