package io.nekohasekai.sagernet.ui.tv

import org.junit.Assert.*
import org.junit.Test

class TvAutoFailoverPolicyTest {
    private val now: Long = 1_700_000_000_000L

    @Test fun disabledModeNeverSwitches() {
        val state = TvFailoverState(enabled = false, fallbackOrder = listOf(2L, 3L))
        assertEquals(TvFailoverAction.NONE, TvAutoFailoverPolicy.decide(currentHealthy = false, state = state, candidateId = 2L, nowMs = now).action)
    }

    @Test fun healthyCurrentConnectionNeverSwitches() {
        val state = TvFailoverState(enabled = true, fallbackOrder = listOf(2L, 3L))
        assertEquals(TvFailoverAction.NONE, TvAutoFailoverPolicy.decide(currentHealthy = true, state = state, candidateId = 2L, nowMs = now).action)
    }

    @Test fun noFallbackConfiguredNeverSwitches() {
        val state = TvFailoverState(enabled = true, fallbackOrder = emptyList())
        assertEquals(TvFailoverAction.NONE, TvAutoFailoverPolicy.decide(currentHealthy = false, state = state, candidateId = 0L, nowMs = now).action)
    }

    @Test fun candidateOutsideUserEnabledFallbackListIsIgnored() {
        val state = TvFailoverState(enabled = true, fallbackOrder = listOf(2L, 3L))
        assertEquals(TvFailoverAction.NONE, TvAutoFailoverPolicy.decide(currentHealthy = false, state = state, candidateId = 99L, nowMs = now).action)
    }

    @Test fun failedCurrentConnectionSwitchesToSelectedFallback() {
        val state = TvFailoverState(enabled = true, fallbackOrder = listOf(2L, 3L))
        val decision = TvAutoFailoverPolicy.decide(currentHealthy = false, state = state, candidateId = 3L, nowMs = now)
        assertEquals(TvFailoverAction.SWITCH_TO, decision.action)
        assertEquals(3L, decision.candidateId)
        assertEquals("connection-lost", decision.reason)
    }

    @Test fun switchAppliesCooldownAndCountsSessionSwitch() {
        val state = TvFailoverState(enabled = true, fallbackOrder = listOf(2L, 3L), maxSwitchesPerSession = 2)
        val next = TvAutoFailoverPolicy.applySwitch(state = state, candidateId = 3L, nowMs = now, cooldownMs = TvAutoFailoverPolicy.DEFAULT_COOLDOWN_MS)
        assertEquals(1, next.switchesThisSession)
        assertEquals(now + TvAutoFailoverPolicy.DEFAULT_COOLDOWN_MS, next.cooldownUntilMs)
        assertEquals(now, next.lastSwitchAtMs)
        assertEquals(listOf(3L), next.triedIds)
    }

    @Test fun switchBeyondSessionCapIsRefused() {
        var state = TvFailoverState(enabled = true, fallbackOrder = listOf(2L, 3L), maxSwitchesPerSession = 1, switchesThisSession = 1)
        val decision = TvAutoFailoverPolicy.decide(currentHealthy = false, state = state, candidateId = 3L, nowMs = now)
        assertEquals(TvFailoverAction.NONE, decision.action)
        state = TvAutoFailoverPolicy.applySwitch(state = state, candidateId = 3L, nowMs = now, cooldownMs = TvAutoFailoverPolicy.DEFAULT_COOLDOWN_MS)
        assertEquals(2, state.switchesThisSession)
    }

    @Test fun cooldownBlocksSwitchUntilElapsed() {
        var state = TvFailoverState(enabled = true, fallbackOrder = listOf(2L, 3L), cooldownUntilMs = now + 1_000L, switchesThisSession = 1)
        assertEquals(TvFailoverAction.NONE, TvAutoFailoverPolicy.decide(currentHealthy = false, state = state, candidateId = 2L, nowMs = now).action)
        assertEquals(TvFailoverAction.SWITCH_TO, TvAutoFailoverPolicy.decide(currentHealthy = false, state = state, candidateId = 2L, nowMs = now + 2_000L).action)
    }

    @Test fun fallbackOrderEncodingKeepsUserOrderAndDropsInvalidIds() {
        assertEquals("3,2", TvAutoFailoverPolicy.encodeFallbackOrder(listOf(3L, 0L, 2L, 3L, -1L)))
        assertEquals("", TvAutoFailoverPolicy.encodeFallbackOrder(emptyList()))
    }

    @Test fun fallbackOrderDecodingToleratesGarbageAndRoundTrips() {
        assertEquals(emptyList<Long>(), TvAutoFailoverPolicy.decodeFallbackOrder(null))
        assertEquals(emptyList<Long>(), TvAutoFailoverPolicy.decodeFallbackOrder(""))
        assertEquals(listOf(2L, 3L), TvAutoFailoverPolicy.decodeFallbackOrder(" 2 , x ,3,2,"))
        val ids = listOf(5L, 1L, 9L)
        assertEquals(ids, TvAutoFailoverPolicy.decodeFallbackOrder(TvAutoFailoverPolicy.encodeFallbackOrder(ids)))
    }

    @Test fun rotationWalksTheWholeUserListAfterTheFailedProfile() {
        val order = listOf(2L, 3L, 4L)
        assertEquals(3L, TvAutoFailoverPolicy.selectNextFallback(order, currentId = 2L, triedIds = setOf(2L)))
        assertEquals(4L, TvAutoFailoverPolicy.selectNextFallback(order, currentId = 3L, triedIds = setOf(2L, 3L)))
        assertEquals(null, TvAutoFailoverPolicy.selectNextFallback(order, currentId = 4L, triedIds = setOf(2L, 3L, 4L)))
    }

    @Test fun neverReturnsAProfileThatAlreadyFailedInThisChain() {
        // The reported loop: Sweden fails, Switzerland works, Switzerland fails, Sweden is chosen
        // again because it still has the lowest saved ping. The failed profile must stay excluded.
        val order = listOf(2L, 3L, 4L)
        val tried = setOf(3L, 2L)
        val next = TvAutoFailoverPolicy.selectNextFallback(order, currentId = 3L, triedIds = tried)
        assertEquals(4L, next)
        assertNotEquals(2L, next)
    }

    @Test fun rotationWrapsAndStartsAtTheTopWhenCurrentIsNotInTheList() {
        val order = listOf(2L, 3L, 4L)
        assertEquals(2L, TvAutoFailoverPolicy.selectNextFallback(order, currentId = 4L, triedIds = setOf(4L)))
        assertEquals(2L, TvAutoFailoverPolicy.selectNextFallback(order, currentId = 99L, triedIds = setOf(99L)))
        assertEquals(3L, TvAutoFailoverPolicy.selectNextFallback(order, currentId = 99L, triedIds = setOf(99L, 2L)))
    }

    @Test fun emptyListHasNoFallback() {
        assertEquals(null, TvAutoFailoverPolicy.selectNextFallback(emptyList(), currentId = 2L, triedIds = setOf(2L)))
    }

    @Test fun immediateSuccessAfterSwitchDoesNotRestartTheChain() {
        // A probe that passes one second after a switch used to clear triedIds and bring a
        // just-failed profile back before the circle was finished.
        assertFalse(TvAutoFailoverPolicy.shouldResetChainOnSuccess(now, lastSwitchAtMs = now - 1_000L))
        assertFalse(TvAutoFailoverPolicy.shouldResetChainOnSuccess(now, lastSwitchAtMs = now - 1L))
    }

    @Test fun successThatHeldAfterTheSwitchRestartsTheChain() {
        assertTrue(TvAutoFailoverPolicy.shouldResetChainOnSuccess(now, lastSwitchAtMs = now - TvAutoFailoverPolicy.STABLE_CONNECTION_MS))
        assertTrue(TvAutoFailoverPolicy.shouldResetChainOnSuccess(now, lastSwitchAtMs = now - TvAutoFailoverPolicy.STABLE_CONNECTION_MS - 1L))
        // No switch happened yet in this chain, so a success is an ordinary reset.
        assertTrue(TvAutoFailoverPolicy.shouldResetChainOnSuccess(now, lastSwitchAtMs = 0L))
    }

    @Test fun pendingCandidateIsRejectedAfterTheModeIsDisabledOrTheListIsEdited() {
        val order = listOf(2L, 3L, 4L)
        assertTrue(TvAutoFailoverPolicy.isCandidateStillAllowed(enabled = true, order = order, candidateId = 3L))
        assertFalse(TvAutoFailoverPolicy.isCandidateStillAllowed(enabled = false, order = order, candidateId = 3L))
        assertFalse(TvAutoFailoverPolicy.isCandidateStillAllowed(enabled = true, order = listOf(2L, 4L), candidateId = 3L))
        assertFalse(TvAutoFailoverPolicy.isCandidateStillAllowed(enabled = true, order = emptyList(), candidateId = 3L))
    }

    @Test fun cancelledChainKeepsTheWholeCircleBeforeRevisitingAFailedProfile() {
        // Regression for rc.167: the chain used to be reset by flapping network identity and by a
        // spurious success, so the walk returned to the profile that had just failed. With the
        // chain kept intact, a three-profile circle has to finish before anything is revisited.
        val order = listOf(2L, 3L, 4L)
        val tried = linkedSetOf(2L, 3L, 4L)
        assertEquals(null, TvAutoFailoverPolicy.selectNextFallback(order, currentId = 4L, triedIds = tried))
    }

    @Test fun singleFailureStarts10sGraceWindowWithoutImmediateSwitch() {
        val tracker = TvFailoverHealthTracker()
        val first = tracker.onResult(
            available = false,
            category = io.nekohasekai.sagernet.group.SubscriptionFailureCategory.TIMEOUT,
            nowMs = now,
            lastSwitchAtMs = 0L,
        )
        assertFalse(first.confirmedFailure)
        assertEquals(1, tracker.consecutiveFailures)
        assertEquals(now, tracker.firstFailureAtMs)
    }

    @Test fun recoveryWithin10SecondsClearsFailureWindow() {
        val tracker = TvFailoverHealthTracker()
        tracker.onResult(
            available = false,
            category = io.nekohasekai.sagernet.group.SubscriptionFailureCategory.TIMEOUT,
            nowMs = now,
            lastSwitchAtMs = 0L,
        )
        val recovered = tracker.onResult(
            available = true,
            category = null,
            nowMs = now + 9_000L,
            lastSwitchAtMs = 0L,
        )
        assertFalse(recovered.confirmedFailure)
        assertEquals(0, tracker.consecutiveFailures)
        assertEquals(0L, tracker.firstFailureAtMs)
    }

    @Test fun failurePersistingAt10SecondsConfirmsFailover() {
        val tracker = TvFailoverHealthTracker()
        assertFalse(
            tracker.onResult(
                available = false,
                category = io.nekohasekai.sagernet.group.SubscriptionFailureCategory.REALITY,
                nowMs = now,
                lastSwitchAtMs = 0L,
            ).confirmedFailure
        )
        assertFalse(
            tracker.onResult(
                available = false,
                category = io.nekohasekai.sagernet.group.SubscriptionFailureCategory.REALITY,
                nowMs = now + 5_000L,
                lastSwitchAtMs = 0L,
            ).confirmedFailure
        )
        assertTrue(
            tracker.onResult(
                available = false,
                category = io.nekohasekai.sagernet.group.SubscriptionFailureCategory.TIMEOUT,
                nowMs = now + TvAutoFailoverPolicy.DEFAULT_CONFIRMATION_MS,
                lastSwitchAtMs = 0L,
            ).confirmedFailure
        )
    }

    @Test fun activeRxTrafficPreventsFalsePositiveFailover() {
        val tracker = TvFailoverHealthTracker()
        tracker.onResult(
            available = false,
            category = io.nekohasekai.sagernet.group.SubscriptionFailureCategory.TIMEOUT,
            nowMs = now,
            lastSwitchAtMs = 0L,
            activeRxBps = 0L,
        )
        assertEquals(1, tracker.consecutiveFailures)
        val guarded = tracker.onResult(
            available = false,
            category = io.nekohasekai.sagernet.group.SubscriptionFailureCategory.TIMEOUT,
            nowMs = now + TvAutoFailoverPolicy.DEFAULT_CONFIRMATION_MS,
            lastSwitchAtMs = 0L,
            activeRxBps = 64_000L,
        )
        assertFalse(guarded.confirmedFailure)
        assertEquals(0, tracker.consecutiveFailures)
    }

    @Test fun busyOrChangedErrorsDoNotTriggerOrResetFailureWindow() {
        val tracker = TvFailoverHealthTracker()
        tracker.onResult(
            available = false,
            category = io.nekohasekai.sagernet.group.SubscriptionFailureCategory.CLOSED,
            nowMs = now,
            lastSwitchAtMs = 0L,
        )
        val busy = tracker.onResult(
            available = false,
            category = io.nekohasekai.sagernet.group.SubscriptionFailureCategory.BUSY,
            nowMs = now + 10_000L,
            lastSwitchAtMs = 0L,
        )
        assertFalse(busy.confirmedFailure)
        assertEquals(1, tracker.consecutiveFailures)
        assertEquals(now, tracker.firstFailureAtMs)
    }

    @Test fun smartBestFallbackPicksHighestRatedHealthyCheckedProfile() {
        val ranked = listOf(10L, 20L, 30L, 40L)
        // Even if current failing profile is 20L (index 1), smart selection picks top-rated 10L
        assertEquals(10L, TvAutoFailoverPolicy.selectBestFallback(ranked, currentId = 20L, triedIds = setOf(20L), failingIds = setOf(30L)))
        // If 10L is currently failing/dead (tier 0) and 30L already tried, skips 10L and picks healthy 40L
        assertEquals(40L, TvAutoFailoverPolicy.selectBestFallback(ranked, currentId = 20L, triedIds = setOf(20L, 30L), failingIds = setOf(10L)))
        // Falls back to untried failing entry only when no healthy candidate remains
        assertEquals(10L, TvAutoFailoverPolicy.selectBestFallback(ranked, currentId = 20L, triedIds = setOf(20L, 30L, 40L), failingIds = setOf(10L)))
    }

    @Test fun degradedOrSlowProfileSwitchesOnlyToHealthyHigherRatedCandidate() {
        assertTrue(
            TvAutoFailoverPolicy.shouldOptimizeDegradedProfile(
                currentScore = 410,
                currentLatencyMs = 1_500,
                candidateId = 34L,
                candidateScore = 620,
                candidateTier = 2,
            )
        )
        assertFalse(
            TvAutoFailoverPolicy.shouldOptimizeDegradedProfile(
                currentScore = 600,
                currentLatencyMs = 90,
                candidateId = 34L,
                candidateScore = 620,
                candidateTier = 2,
            )
        )
        assertFalse(
            TvAutoFailoverPolicy.shouldOptimizeDegradedProfile(
                currentScore = 200,
                currentLatencyMs = 2_000,
                candidateId = 16L,
                candidateScore = 300,
                candidateTier = 0,
            )
        )
    }

    @Test fun speedScoreRewardsMeasuredThroughputOverUnmeasuredZero() {
        val unmeasured = ProfileQualityStats(profileId = 1L, checksTotal = 20, checksPassed = 20, ewmaRttMs = 80, lastRttMs = 80, ewmaRxBps = 0L)
        val fast = ProfileQualityStats(profileId = 1L, checksTotal = 20, checksPassed = 20, ewmaRttMs = 80, lastRttMs = 80, ewmaRxBps = 500_000L)
        val faster = ProfileQualityStats(profileId = 1L, checksTotal = 20, checksPassed = 20, ewmaRttMs = 80, lastRttMs = 80, ewmaRxBps = 2_000_000L)
        val s0 = TvProfileQualityScorer.score(unmeasured, 80, 1, now)
        val s1 = TvProfileQualityScorer.score(fast, 80, 1, now)
        val s2 = TvProfileQualityScorer.score(faster, 80, 1, now)
        assertTrue("Expected fast ($s1) > unmeasured ($s0)", s1 > s0)
        assertTrue("Expected faster ($s2) > fast ($s1)", s2 > s1)
    }

    @Test fun apkPushPolicyValidatesNamesHashesAndLanUrls() {
        assertEquals("tunxbox-rc.apk", io.nekohasekai.sagernet.ui.update.ApkPushPolicy.sanitizeFileName("../dir/tunxbox-rc.apk"))
        assertEquals("update.apk", io.nekohasekai.sagernet.ui.update.ApkPushPolicy.sanitizeFileName("update"))
        val sha = io.nekohasekai.sagernet.ui.update.ApkPushPolicy.normalizeSha256("A".repeat(64))
        assertEquals("a".repeat(64), sha)
        io.nekohasekai.sagernet.ui.update.ApkPushPolicy.validatePullUrl("http://192.168.0.20:8080/app.apk")
        io.nekohasekai.sagernet.ui.update.ApkPushPolicy.validatePullUrl("https://github.com/LeonidYasin/TunXBox/releases/download/v1.7.0-rc/a.apk")
        var rejectedPublicHttp = false
        try {
            io.nekohasekai.sagernet.ui.update.ApkPushPolicy.validatePullUrl("http://8.8.8.8/evil.apk")
        } catch (_: IllegalArgumentException) {
            rejectedPublicHttp = true
        }
        assertTrue(rejectedPublicHttp)
    }

    @Test fun failoverReloadTriggersWhenSameRunningProxySwitchedToDifferentTarget() {
        assertTrue(
            TvAutoFailoverPolicy.shouldReloadAfterSwitch(
                isConnected = true,
                sameRunningProxy = true,
                chosenId = 128L,
                currentRunningId = 215L,
            )
        )
        assertFalse(
            TvAutoFailoverPolicy.shouldReloadAfterSwitch(
                isConnected = true,
                sameRunningProxy = false,
                chosenId = 128L,
                currentRunningId = 215L,
            )
        )
        assertFalse(
            TvAutoFailoverPolicy.shouldReloadAfterSwitch(
                isConnected = false,
                sameRunningProxy = true,
                chosenId = 128L,
                currentRunningId = 215L,
            )
        )
        assertFalse(
            TvAutoFailoverPolicy.shouldReloadAfterSwitch(
                isConnected = true,
                sameRunningProxy = true,
                chosenId = 215L,
                currentRunningId = 215L,
            )
        )
        assertFalse(
            TvAutoFailoverPolicy.shouldReloadAfterSwitch(
                isConnected = true,
                sameRunningProxy = true,
                chosenId = null,
                currentRunningId = 215L,
            )
        )
    }
}
