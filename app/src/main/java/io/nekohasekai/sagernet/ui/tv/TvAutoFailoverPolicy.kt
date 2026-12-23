package io.nekohasekai.sagernet.ui.tv

/**
 * Opt-in automatic failover for the active TV/phone profile.
 *
 * Concept: when the current connection fails or is lost and the user enabled the
 * auto-switch mode with a fallback list, the active profile moves to the next entry of the
 * user-ordered list. Every profile of the list is tried at most once per failover chain, so a
 * dead provider cannot bounce the connection between the same two profiles: the chain walks the
 * whole list and then stops for manual diagnosis. Manual selection, a settings change or a
 * success that stayed healthy after the last switch restart the chain; a single probe that passes
 * right after a switch does not, because it used to bring a just-failed profile back before the
 * circle was finished.
 *
 * Safety rails: manual override wins, cooldown plus hysteresis, and a per-session switch cap.
 */
enum class TvFailoverAction { NONE, SWITCH_TO }

const val DEFAULT_MAX_SWITCHES: Int = 2

data class TvFailoverDecision(val action: TvFailoverAction, val candidateId: Long = -1L, val reason: String? = null)

data class TvFailoverState(
    val enabled: Boolean = false,
    val fallbackOrder: List<Long> = emptyList(),
    val cooldownUntilMs: Long = 0L,
    val lastSwitchAtMs: Long = 0L,
    val switchesThisSession: Int = 0,
    val maxSwitchesPerSession: Int = DEFAULT_MAX_SWITCHES,
    val triedIds: List<Long> = emptyList(),
) {
    fun canSwitch(nowMs: Long): Boolean = enabled && fallbackOrder.isNotEmpty() && switchesThisSession < maxSwitchesPerSession && nowMs >= cooldownUntilMs
}

object TvAutoFailoverPolicy {
    const val DEFAULT_COOLDOWN_MS: Long = 30_000L
    const val DEFAULT_MONITOR_COOLDOWN_MS: Long = 15_000L
    const val DEFAULT_CHECK_INTERVAL_MS: Long = 10_000L
    const val DEFAULT_CONFIRMATION_MS: Long = 20_000L
    const val INITIAL_CHECK_DELAY_MS: Long = 2_000L
    const val MIN_ACTIVE_RX_BPS: Long = 8_192L

    /**
     * A single successful check right after a switch proves almost nothing: the profile may pass
     * one URL probe and fail the next second. Resetting the whole chain on such a check made the
     * walk start over and pick a profile that had just failed, while the circle was not finished.
     * The chain is reset only once a success has held for this long after the last switch.
     */
    const val STABLE_CONNECTION_MS: Long = 60_000L

    /** True when a successful check is old enough to mean the switch actually worked. */
    fun shouldResetChainOnSuccess(nowMs: Long, lastSwitchAtMs: Long, stableMs: Long = STABLE_CONNECTION_MS): Boolean =
        lastSwitchAtMs <= 0L || nowMs - lastSwitchAtMs >= stableMs

    /**
     * The optimistic switch decision is made before the cooldown wait. The user may turn the mode
     * off (or edit the list) while that wait is still running, so the candidate is re-checked
     * against the live settings right before the switch is executed.
     */
    fun isCandidateStillAllowed(enabled: Boolean, order: List<Long>, candidateId: Long): Boolean =
        enabled && candidateId in order

    /**
     * Next profile in the user's order after [currentId], wrapping around and skipping every
     * profile already tried in this chain. The just-failed profile is always in [triedIds]; the
     * explicit check keeps it out even if the caller forgot to add it.
     *
     * Rotation instead of "lowest saved ping" is deliberate: saved pings go stale and the lowest
     * one is usually the profile that just failed, which made two profiles trade places forever.
     */
    fun selectNextFallback(fallbackOrder: List<Long>, currentId: Long, triedIds: Set<Long>): Long? {
        if (fallbackOrder.isEmpty()) return null
        val start = fallbackOrder.indexOf(currentId)
        val rotated = if (start >= 0) fallbackOrder.drop(start + 1) + fallbackOrder.take(start + 1) else fallbackOrder
        return rotated.firstOrNull { it != currentId && it !in triedIds }
    }

    /**
     * Smart selection over a rating-sorted fallback list (highest quality + speed first):
     * skips [currentId] and [triedIds], prefers healthy/untested profiles over known [failingIds],
     * and falls back to the top-ranked untried failing entry only if no healthy candidate remains.
     */
    fun selectBestFallback(
        rankedOrder: List<Long>,
        currentId: Long,
        triedIds: Set<Long>,
        failingIds: Set<Long> = emptySet(),
    ): Long? {
        if (rankedOrder.isEmpty()) return null
        val eligible = rankedOrder.filter { it != currentId && it !in triedIds }
        if (eligible.isEmpty()) return null
        return eligible.firstOrNull { it !in failingIds } ?: eligible.first()
    }

    /**
     * Returns true when a degraded/stalled active profile should proactively switch to a
     * clearly superior healthy candidate from the user's checked failover list.
     */
    fun shouldOptimizeDegradedProfile(
        currentScore: Int,
        currentLatencyMs: Int,
        candidateId: Long?,
        candidateScore: Int,
        candidateTier: Int,
        minScoreLead: Int = 80,
    ): Boolean {
        if (candidateId == null || candidateId <= 0L) return false
        if (candidateTier < 2) return false
        if (currentLatencyMs >= TvYoutubeStallDetector.DEFAULT_HIGH_LATENCY_MS && candidateScore > currentScore) {
            return true
        }
        return candidateScore >= currentScore + minScoreLead
    }

    /** Stable preference encoding: positive profile ids only, user order preserved, no duplicates. */
    fun encodeFallbackOrder(ids: List<Long>): String = ids.filter { it > 0L }.distinct().joinToString(",")

    fun decodeFallbackOrder(raw: String?): List<Long> = raw
        ?.split(',')
        ?.mapNotNull { it.trim().toLongOrNull() }
        ?.filter { it > 0L }
        ?.distinct()
        ?: emptyList()

    fun decide(currentHealthy: Boolean, state: TvFailoverState, candidateId: Long, nowMs: Long): TvFailoverDecision {
        if (!state.enabled) return TvFailoverDecision(TvFailoverAction.NONE, reason = "disabled")
        if (state.fallbackOrder.isEmpty()) return TvFailoverDecision(TvFailoverAction.NONE, reason = "no-fallback")
        if (currentHealthy) return TvFailoverDecision(TvFailoverAction.NONE, reason = "healthy")
        if (candidateId <= 0L || candidateId !in state.fallbackOrder) return TvFailoverDecision(TvFailoverAction.NONE, reason = "not-enabled")
        if (!state.canSwitch(nowMs)) return TvFailoverDecision(TvFailoverAction.NONE, reason = "cooldown-or-cap")
        return TvFailoverDecision(TvFailoverAction.SWITCH_TO, candidateId, reason = "connection-lost")
    }

    fun applySwitch(state: TvFailoverState, candidateId: Long, nowMs: Long, cooldownMs: Long = DEFAULT_COOLDOWN_MS): TvFailoverState =
        state.copy(
            lastSwitchAtMs = nowMs,
            cooldownUntilMs = nowMs + cooldownMs,
            switchesThisSession = state.switchesThisSession + 1,
            triedIds = (state.triedIds + candidateId).distinct(),
        )

    /**
     * Auto-failover must still reload `:bg` after [DataStore.selectedProxy] and UI selector
     * callbacks have been notified of [chosenId]; only skip reload if VPN disconnected or a newer
     * manual/service reload has already replaced the captured proxy instance.
     */
    fun shouldReloadAfterSwitch(
        isConnected: Boolean,
        sameRunningProxy: Boolean,
        chosenId: Long?,
        currentRunningId: Long,
    ): Boolean = isConnected && sameRunningProxy && chosenId != null && chosenId > 0L && chosenId != currentRunningId
}

data class TvFailoverHealthEvaluation(
    val confirmedFailure: Boolean,
    val resetStableChain: Boolean,
)

/**
 * Confirms persistent unreachability across two consecutive checks spaced by [confirmationMs]
 * (10s default) so brief jitter never switches profiles while real outages switch promptly.
 */
class TvFailoverHealthTracker {
    var firstFailureAtMs: Long = 0L
        private set
    var consecutiveFailures: Int = 0
        private set

    fun reset() {
        firstFailureAtMs = 0L
        consecutiveFailures = 0
    }

    fun onResult(
        available: Boolean,
        category: io.nekohasekai.sagernet.group.SubscriptionFailureCategory?,
        nowMs: Long,
        lastSwitchAtMs: Long,
        confirmationMs: Long = TvAutoFailoverPolicy.DEFAULT_CONFIRMATION_MS,
        stableMs: Long = TvAutoFailoverPolicy.STABLE_CONNECTION_MS,
        activeRxBps: Long = 0L,
    ): TvFailoverHealthEvaluation {
        if (available || activeRxBps >= TvAutoFailoverPolicy.MIN_ACTIVE_RX_BPS) {
            reset()
            return TvFailoverHealthEvaluation(
                confirmedFailure = false,
                resetStableChain = TvAutoFailoverPolicy.shouldResetChainOnSuccess(nowMs, lastSwitchAtMs, stableMs),
            )
        }
        if (category == io.nekohasekai.sagernet.group.SubscriptionFailureCategory.BUSY ||
            category == io.nekohasekai.sagernet.group.SubscriptionFailureCategory.CHANGED
        ) {
            return TvFailoverHealthEvaluation(confirmedFailure = false, resetStableChain = false)
        }
        if (consecutiveFailures == 0) {
            firstFailureAtMs = nowMs
        }
        consecutiveFailures += 1
        val confirmed = consecutiveFailures >= 3 && (nowMs - firstFailureAtMs) >= confirmationMs
        return TvFailoverHealthEvaluation(confirmedFailure = confirmed, resetStableChain = false)
    }
}
