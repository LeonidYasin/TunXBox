package io.nekohasekai.sagernet.ui.tv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProfileQualityMonitorPolicyTest {

    @Test fun firstRunWithUntestedProfilesIsDueImmediatelyRegardlessOfInterval() {
        assertTrue(
            ProfileQualityMonitorPolicy.isCheckDue(
                lastGroupCheckAtMs = 0L,
                hasUntestedProfiles = true,
                nowMs = 1_000_000L,
                intervalMinutes = 0,
            ),
        )
        assertTrue(
            ProfileQualityMonitorPolicy.isCheckDue(
                lastGroupCheckAtMs = 999_000L,
                hasUntestedProfiles = true,
                nowMs = 1_000_000L,
                intervalMinutes = 60,
            ),
        )
    }

    @Test fun testedGroupRespectsConfigurableIntervalAndDisabledZero() {
        val now = 10_000_000L
        assertFalse(
            ProfileQualityMonitorPolicy.isCheckDue(
                lastGroupCheckAtMs = now - 59 * 60_000L,
                hasUntestedProfiles = false,
                nowMs = now,
                intervalMinutes = 60,
            ),
        )
        assertTrue(
            ProfileQualityMonitorPolicy.isCheckDue(
                lastGroupCheckAtMs = now - 60 * 60_000L,
                hasUntestedProfiles = false,
                nowMs = now,
                intervalMinutes = 60,
            ),
        )
        assertFalse(
            ProfileQualityMonitorPolicy.isCheckDue(
                lastGroupCheckAtMs = now - 10_000_000L,
                hasUntestedProfiles = false,
                nowMs = now,
                intervalMinutes = 0,
            ),
        )
    }

    @Test fun normalizeIntervalFallsBackToDefaultOnUnsupportedValues() {
        assertEquals(60, ProfileQualityMonitorPolicy.normalizeIntervalMinutes(42))
        assertEquals(15, ProfileQualityMonitorPolicy.normalizeIntervalMinutes(15))
        assertEquals(0, ProfileQualityMonitorPolicy.normalizeIntervalMinutes(0))
    }

    @Test fun speedProbeRunsOnlyForPassingProfilesWhenEnabledAndMissingOrStale() {
        val now = 20_000_000L
        assertFalse(
            ProfileQualityMonitorPolicy.shouldRunSpeedProbe(
                stats = null,
                passedUrlProbe = false,
                measureSpeedEnabled = true,
                forceSpeed = true,
                nowMs = now,
                intervalMinutes = 60,
            ),
        )
        assertTrue(
            ProfileQualityMonitorPolicy.shouldRunSpeedProbe(
                stats = ProfileQualityStats(profileId = 1L, ewmaRxBps = 0L),
                passedUrlProbe = true,
                measureSpeedEnabled = true,
                forceSpeed = false,
                nowMs = now,
                intervalMinutes = 60,
            ),
        )
        assertFalse(
            ProfileQualityMonitorPolicy.shouldRunSpeedProbe(
                stats = ProfileQualityStats(profileId = 1L, ewmaRxBps = 500_000L, lastCheckAtMs = now - 10 * 60_000L),
                passedUrlProbe = true,
                measureSpeedEnabled = true,
                forceSpeed = false,
                nowMs = now,
                intervalMinutes = 60,
            ),
        )
    }
}
