package io.nekohasekai.sagernet.ui.tv

import io.nekohasekai.sagernet.group.SubscriptionFailureCategory
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TvOverlayPolicyTest {

    @Test
    fun `cooldown gate respects OFF, ALERTS_ONLY, and ALL modes`() {
        val gate = TvOverlayCooldownGate()
        val fail = TvOverlayMessage(TvOverlayEventKind.PROBE_FIRST_FAIL, TvOverlaySeverity.WARNING, "Warn", "detail")
        val latency = TvOverlayMessage(TvOverlayEventKind.HIGH_LATENCY, TvOverlaySeverity.WARNING, "Slow", "1500 ms")
        val testBanner = TvOverlayMessage(TvOverlayEventKind.TEST, TvOverlaySeverity.INFO, "Test", "ok")

        assertFalse(gate.shouldShow(TvOverlayMode.OFF, fail, nowMs = 1_000L))
        assertTrue(gate.shouldShow(TvOverlayMode.OFF, testBanner, nowMs = 1_500L))

        assertTrue(gate.shouldShow(TvOverlayMode.ALERTS_ONLY, fail, nowMs = 2_000L))
        assertFalse(gate.shouldShow(TvOverlayMode.ALERTS_ONLY, latency, nowMs = 2_500L))

        assertTrue(gate.shouldShow(TvOverlayMode.ALL, latency, nowMs = 3_000L))
    }

    @Test
    fun `cooldown gate suppresses spam within per-kind cooldown window`() {
        val gate = TvOverlayCooldownGate()
        val latency1 = TvOverlayMessage(TvOverlayEventKind.HIGH_LATENCY, TvOverlaySeverity.WARNING, "Slow", "1400 ms")
        val latency2 = TvOverlayMessage(TvOverlayEventKind.HIGH_LATENCY, TvOverlaySeverity.WARNING, "Slow", "1600 ms")

        assertTrue(gate.shouldShow(TvOverlayMode.ALL, latency1, nowMs = 10_000L))
        assertFalse(gate.shouldShow(TvOverlayMode.ALL, latency2, nowMs = 30_000L))
        assertTrue(gate.shouldShow(TvOverlayMode.ALL, latency2, nowMs = 75_000L))
    }

    @Test
    fun `stall detector requires consecutive high latency probes and resets on fast probe`() {
        val detector = TvYoutubeStallDetector(highLatencyThresholdMs = 1_200, stallDurationMs = 6_000L)

        assertFalse(detector.onUrlProbe(available = true, latencyMs = 1_450))
        assertTrue(detector.onUrlProbe(available = true, latencyMs = 1_300))

        // Healthy latency resets streak cleanly.
        assertFalse(detector.onUrlProbe(available = true, latencyMs = 90))
        assertFalse(detector.onUrlProbe(available = true, latencyMs = 1_500))
    }

    @Test
    fun `stall detector triggers when outbound traffic flows with zero inbound for 6s`() {
        val detector = TvYoutubeStallDetector(highLatencyThresholdMs = 1_200, stallDurationMs = 6_000L)

        assertFalse(detector.onTrafficSample(txRateBps = 2_048L, rxRateBps = 0L, nowMs = 1_000L))
        assertFalse(detector.onTrafficSample(txRateBps = 1_024L, rxRateBps = 0L, nowMs = 5_000L))
        assertTrue(detector.onTrafficSample(txRateBps = 1_024L, rxRateBps = 0L, nowMs = 7_500L))

        // Incoming packets clear stall state.
        assertFalse(detector.onTrafficSample(txRateBps = 1_024L, rxRateBps = 10_000L, nowMs = 8_000L))
        assertFalse(detector.onTrafficSample(txRateBps = 1_024L, rxRateBps = 0L, nowMs = 9_000L))
    }

    @Test
    fun `failure category descriptions are non-empty across all categories`() {
        SubscriptionFailureCategory.entries.forEach { cat ->
            assertTrue(TvOverlayFailureText.describeCategoryRu(cat).isNotBlank())
        }
        assertTrue(TvOverlayFailureText.describeCategoryRu(null).isNotBlank())
    }

    @Test
    fun `overlay duration defaults to 5s and clamps cleanly`() {
        org.junit.Assert.assertEquals(5, TvOverlayDurationPolicy.DEFAULT_SECONDS)
        org.junit.Assert.assertEquals(2, TvOverlayDurationPolicy.normalizeSeconds(0))
        org.junit.Assert.assertEquals(7, TvOverlayDurationPolicy.normalizeSeconds(7))
        org.junit.Assert.assertEquals(15, TvOverlayDurationPolicy.normalizeSeconds(99))
        org.junit.Assert.assertEquals(TvOverlayMode.ALERTS_ONLY, TvOverlayMode.fromId("alerts_only"))
        org.junit.Assert.assertEquals(TvOverlayMode.ALERTS_ONLY, TvOverlayMode.fromId("alerts"))
    }
}
