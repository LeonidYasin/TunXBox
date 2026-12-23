package io.nekohasekai.sagernet.ui.tv

import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.database.SagerDatabase

/**
 * Coordinates background rating-based sorting of the user-checked auto-failover list
 * and intelligent selection of the highest-ranked healthy profile on failure or degradation.
 */
object TvAutoFailoverCoordinator {

    fun reRankCheckedProfiles(
        nowMs: Long = System.currentTimeMillis(),
        forceSort: Boolean = false,
    ): List<Long> {
        val current = TvAutoFailoverPreferences.fallbackOrder
        if (current.isEmpty()) return emptyList()
        if (!forceSort && !TvAutoFailoverPreferences.smartRankingEnabled) return current

        val all = SagerDatabase.proxyDao.getAll()
        val byId = all.associateBy { it.id }
        val checkedEntities = current
            .mapNotNull { byId[it] }
            .filter { ProfileCatalogPolicy.isEligibleFailoverProfile(it.toFailoverCandidateInfo()) }
        val cleanedIds = checkedEntities.map { it.id }
        if (cleanedIds.isEmpty()) {
            TvAutoFailoverPreferences.fallbackOrder = emptyList()
            return emptyList()
        }

        val sortedIds = ProfileQualityStore.sortEntities(checkedEntities, nowMs = nowMs).map { it.id }
        if (sortedIds != current) {
            TvAutoFailoverPreferences.fallbackOrder = sortedIds
        }
        val cleanedSet = cleanedIds.toSet()
        return sortedIds.filter { it in cleanedSet }
    }

    fun selectBestTarget(
        failedId: Long,
        triedIds: Set<Long>,
        explicitOrder: List<Long>? = null,
    ): Long? {
        if (!TvAutoFailoverPreferences.smartRankingEnabled) {
            val order = explicitOrder ?: TvAutoFailoverPreferences.fallbackOrder
            return TvAutoFailoverPolicy.selectNextFallback(order, failedId, triedIds)
        }
        val ranked = if (explicitOrder != null && explicitOrder != TvAutoFailoverPreferences.fallbackOrder) {
            val byId = SagerDatabase.proxyDao.getAll().associateBy { it.id }
            val entities = explicitOrder.mapNotNull { byId[it] }
            ProfileQualityStore.sortEntities(entities).map { it.id }
        } else {
            reRankCheckedProfiles()
        }
        val stats = ProfileQualityStore.readAll()
        val failingIds = SagerDatabase.proxyDao.getAll()
            .filter { p -> p.id in ranked && TvProfileQualityScorer.tier(stats[p.id], p.status) == 0 }
            .map { it.id }
            .toSet()
        return TvAutoFailoverPolicy.selectBestFallback(ranked, failedId, triedIds, failingIds)
    }

    fun findUpgradeCandidateOnDegradation(
        activeId: Long,
        activeLatencyMs: Int,
        triedIds: Set<Long>,
    ): Long? {
        if (!TvAutoFailoverPreferences.enabled || !TvAutoFailoverPreferences.smartRankingEnabled) return null
        val ranked = reRankCheckedProfiles()
        if (ranked.isEmpty()) return null
        val all = SagerDatabase.proxyDao.getAll().associateBy { it.id }
        val stats = ProfileQualityStore.readAll()
        val nowMs = System.currentTimeMillis()

        val failingIds = ranked.filter { id ->
            val entity = all[id]
            TvProfileQualityScorer.tier(stats[id], entity?.status ?: 0) == 0
        }.toSet()

        val candidateId = TvAutoFailoverPolicy.selectBestFallback(ranked, activeId, triedIds, failingIds) ?: return null
        if (candidateId in failingIds) return null

        val candidateEntity: ProxyEntity = all[candidateId] ?: return null
        val activeEntity: ProxyEntity? = all[activeId]
        val currentScore = TvProfileQualityScorer.score(
            stats[activeId],
            activeEntity?.ping ?: 0,
            activeEntity?.status ?: 0,
            nowMs,
        )
        val candidateScore = TvProfileQualityScorer.score(
            stats[candidateId],
            candidateEntity.ping,
            candidateEntity.status,
            nowMs,
        )
        val candidateTier = TvProfileQualityScorer.tier(stats[candidateId], candidateEntity.status)
        return candidateId.takeIf {
            TvAutoFailoverPolicy.shouldOptimizeDegradedProfile(
                currentScore = currentScore,
                currentLatencyMs = activeLatencyMs,
                candidateId = candidateId,
                candidateScore = candidateScore,
                candidateTier = candidateTier,
            )
        }
    }

    /**
     * Keeps Auto-Failover backup lists clean and automatically merges newly added subscription
     * nodes when the updated group belongs to the failover pool or is currently selected.
     */
    fun onGroupSubscriptionUpdated(groupId: Long) {
        val current = TvAutoFailoverPreferences.fallbackOrder
        val enabled = TvAutoFailoverPreferences.enabled
        val all = SagerDatabase.proxyDao.getAll()
        val eligibleAll = all.filter { ProfileCatalogPolicy.isEligibleFailoverProfile(it) }
        val updatedGroupEligibleIds = eligibleAll.filter { it.groupId == groupId }.map { it.id }
        val allEligibleIds = eligibleAll.map { it.id }.toSet()

        val synced = SubscriptionFailoverSyncPolicy.syncOrderAfterGroupUpdate(
            currentOrder = current,
            failoverEnabled = enabled,
            updatedGroupId = groupId,
            selectedGroupId = DataStore.selectedGroup,
            updatedGroupEligibleIds = updatedGroupEligibleIds,
            allEligibleIds = allEligibleIds,
        )
        if (synced != current) {
            TvAutoFailoverPreferences.fallbackOrder = synced
            if (synced.isEmpty() && enabled) {
                TvAutoFailoverPreferences.enabled = false
            }
        }
        if (TvAutoFailoverPreferences.smartRankingEnabled && synced.isNotEmpty()) {
            reRankCheckedProfiles()
        }
    }
}
