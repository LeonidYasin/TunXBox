package io.nekohasekai.sagernet.ui.tv

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.SystemClock
import io.nekohasekai.sagernet.bg.BaseService
import io.nekohasekai.sagernet.bg.proto.SpeedTestInstance
import io.nekohasekai.sagernet.byedpi.ByeDpiAutoTuner
import io.nekohasekai.sagernet.byedpi.ByeDpiPresets
import io.nekohasekai.sagernet.byedpi.ByeDpiProfileStore
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.GroupManager
import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.database.SagerDatabase
import io.nekohasekai.sagernet.group.BoundedConnectionCheck
import io.nekohasekai.sagernet.group.ConnectionTestResult
import io.nekohasekai.sagernet.group.SubscriptionFailureCategory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

data class ProfileQualityMonitorProgress(
    val groupId: Long,
    val completed: Int,
    val total: Int,
    val currentProfileName: String = "",
    val stage: String = "",
)

/**
 * Pure JVM scheduling and staleness policy for background profile quality + speed monitoring.
 */
object ProfileQualityMonitorPolicy {
    const val DEFAULT_INTERVAL_MINUTES = 60
    val SUPPORTED_INTERVALS_MINUTES = listOf(0, 15, 30, 60, 180, 360, 1440)

    fun normalizeIntervalMinutes(raw: Int): Int =
        raw.takeIf { it in SUPPORTED_INTERVALS_MINUTES } ?: DEFAULT_INTERVAL_MINUTES

    fun isCheckDue(
        lastGroupCheckAtMs: Long,
        hasUntestedProfiles: Boolean,
        nowMs: Long,
        intervalMinutes: Int,
    ): Boolean {
        if (hasUntestedProfiles) return true
        if (intervalMinutes <= 0) return false
        if (lastGroupCheckAtMs <= 0L || nowMs < lastGroupCheckAtMs) return true
        return (nowMs - lastGroupCheckAtMs) >= intervalMinutes * 60_000L
    }

    fun shouldRunSpeedProbe(
        stats: ProfileQualityStats?,
        passedUrlProbe: Boolean,
        measureSpeedEnabled: Boolean,
        forceSpeed: Boolean,
        nowMs: Long,
        intervalMinutes: Int,
    ): Boolean {
        if (!passedUrlProbe || !measureSpeedEnabled) return false
        if (forceSpeed || stats == null || stats.ewmaRxBps <= 0L) return true
        val refreshWindowMs = maxOf(60, intervalMinutes) * 60_000L
        return stats.lastCheckAtMs <= 0L || (nowMs - stats.lastCheckAtMs) >= refreshWindowMs
    }
}

/**
 * Coordinates non-blocking background profile quality + speed checks across groups.
 * All probes run isolated via [BoundedConnectionCheck] / `protect_path` so live VPN sessions stay intact.
 */
object ProfileQualityBackgroundManager {
    private const val PREF_FILE = "tunxbox_profile_quality_monitor_v1"
    private const val KEY_INTERVAL_MINUTES = "interval_minutes"
    private const val KEY_MEASURE_SPEED = "measure_speed"
    private const val KEY_LAST_CHECK_PREFIX = "last_check_"
    const val ACTION_PROGRESS = "io.nekohasekai.sagernet.ACTION_PROFILE_QUALITY_PROGRESS"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val runMutex = Mutex()
    private val worker = BoundedConnectionCheck()
    private val listeners = CopyOnWriteArrayList<(ProfileQualityMonitorProgress?) -> Unit>()

    @Volatile
    private var periodicJob: Job? = null

    @Volatile
    private var activeGroupJob: Job? = null

    @Volatile
    var currentProgress: ProfileQualityMonitorProgress? = null
        private set

    fun addListener(listener: (ProfileQualityMonitorProgress?) -> Unit) {
        listeners.addIfAbsent(listener)
    }

    fun removeListener(listener: (ProfileQualityMonitorProgress?) -> Unit) {
        listeners.remove(listener)
    }

    fun intervalMinutes(context: Context): Int {
        val prefs = (context.applicationContext ?: context).getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE)
        return ProfileQualityMonitorPolicy.normalizeIntervalMinutes(
            prefs.getInt(KEY_INTERVAL_MINUTES, ProfileQualityMonitorPolicy.DEFAULT_INTERVAL_MINUTES),
        )
    }

    fun setIntervalMinutes(context: Context, minutes: Int) {
        val normalized = ProfileQualityMonitorPolicy.normalizeIntervalMinutes(minutes)
        (context.applicationContext ?: context)
            .getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE)
            .edit()
            .putInt(KEY_INTERVAL_MINUTES, normalized)
            .apply()
        ensureScheduled(context)
    }

    fun measureSpeedEnabled(context: Context): Boolean =
        (context.applicationContext ?: context)
            .getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE)
            .getBoolean(KEY_MEASURE_SPEED, true)

    fun setMeasureSpeedEnabled(context: Context, enabled: Boolean) {
        (context.applicationContext ?: context)
            .getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_MEASURE_SPEED, enabled)
            .apply()
    }

    fun lastGroupCheckAt(context: Context, groupId: Long): Long =
        (context.applicationContext ?: context)
            .getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE)
            .getLong("$KEY_LAST_CHECK_PREFIX$groupId", 0L)

    private fun markGroupChecked(context: Context, groupId: Long, atMs: Long = System.currentTimeMillis()) {
        (context.applicationContext ?: context)
            .getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE)
            .edit()
            .putLong("$KEY_LAST_CHECK_PREFIX$groupId", atMs)
            .apply()
    }

    fun isRunning(groupId: Long? = null): Boolean {
        val p = currentProgress ?: return false
        return groupId == null || p.groupId == groupId
    }

    fun stopCurrentCheck() {
        activeGroupJob?.cancel()
        activeGroupJob = null
    }

    fun ensureScheduled(context: Context) {
        val appContext = context.applicationContext ?: context
        if (periodicJob?.isActive == true) return
        periodicJob = scope.launch {
            delay(4_000L)
            while (true) {
                if (hasInternetCapability(appContext)) {
                    runAutomaticDueGroups(appContext)
                }
                val intervalMin = intervalMinutes(appContext)
                val sleepMinutes = if (intervalMin > 0) intervalMin.coerceAtMost(60) else 60
                delay(sleepMinutes * 60_000L)
            }
        }
    }

    fun triggerAllDueNow(context: Context, force: Boolean = true) {
        val appContext = context.applicationContext ?: context
        scope.launch {
            runAutomaticDueGroups(appContext, forceAll = force)
        }
    }

    fun startExplicitGroupCheck(
        context: Context,
        groupId: Long,
        onComplete: ((List<TvQualityResult>) -> Unit)? = null,
    ): Job {
        val appContext = context.applicationContext ?: context
        activeGroupJob?.cancel()
        val job = scope.launch {
            val results = checkGroupInternal(appContext, groupId, forceSpeed = measureSpeedEnabled(appContext))
            if (results != null && onComplete != null) {
                withContext(Dispatchers.Main) { onComplete(results) }
            }
        }
        activeGroupJob = job
        return job
    }

    fun startExplicitGroupByeDpiTune(
        context: Context,
        groupId: Long,
        onComplete: ((Int, Int) -> Unit)? = null,
    ): Job {
        val appContext = context.applicationContext ?: context
        activeGroupJob?.cancel()
        val job = scope.launch {
            if (!runMutex.tryLock()) return@launch
            var tunedCount = 0
            var improvedCount = 0
            try {
                val targets = SagerDatabase.proxyDao.getByGroup(groupId).filter { entity ->
                    ByeDpiPresets.supportsByeDpiBean(runCatching { entity.requireBean() }.getOrNull())
                }
                targets.forEachIndexed { index, profile ->
                    currentProgress = ProfileQualityMonitorProgress(
                        groupId = groupId,
                        completed = index,
                        total = targets.size,
                        currentProfileName = profile.displayName(),
                        stage = "BYEDPI_TUNE",
                    )
                    notifyListeners(appContext)
                    val report = ByeDpiAutoTuner.tuneProfile(profile, quickMode = true)
                    if (report != null) {
                        tunedCount++
                        if (report.decision.chosenModeOrPresetId != ByeDpiPresets.MODE_OFF) {
                            improvedCount++
                        }
                    }
                    delay(100L)
                }
                if (TvAutoFailoverPreferences.enabled && TvAutoFailoverPreferences.smartRankingEnabled) {
                    TvAutoFailoverCoordinator.reRankCheckedProfiles()
                }
                GroupManager.postReload(groupId)
            } finally {
                currentProgress = null
                notifyListeners(appContext)
                runMutex.unlock()
            }
            withContext(Dispatchers.Main) {
                onComplete?.invoke(tunedCount, improvedCount)
            }
        }
        activeGroupJob = job
        return job
    }

    private suspend fun runAutomaticDueGroups(context: Context, forceAll: Boolean = false) {
        if (!runMutex.tryLock()) return
        try {
            val groups = SagerDatabase.groupDao.allGroups()
            if (groups.isEmpty()) return
            val ordered = groups.sortedByDescending { it.id == DataStore.selectedGroup }
            val interval = intervalMinutes(context)
            val stats = ProfileQualityStore.readAll()
            val nowMs = System.currentTimeMillis()
            for (group in ordered) {
                val profiles = SagerDatabase.proxyDao.getByGroup(group.id)
                if (profiles.isEmpty()) continue
                val hasUntested = profiles.any { stats[it.id] == null && it.status == 0 }
                val lastAt = lastGroupCheckAt(context, group.id)
                if (forceAll || ProfileQualityMonitorPolicy.isCheckDue(lastAt, hasUntested, nowMs, interval)) {
                    checkGroupInternalLocked(context, group.id, forceSpeed = forceAll)
                }
            }
        } finally {
            runMutex.unlock()
        }
    }

    private suspend fun checkGroupInternal(
        context: Context,
        groupId: Long,
        forceSpeed: Boolean,
    ): List<TvQualityResult>? {
        if (!runMutex.tryLock()) return null
        return try {
            checkGroupInternalLocked(context, groupId, forceSpeed)
        } finally {
            runMutex.unlock()
        }
    }

    private suspend fun checkGroupInternalLocked(
        context: Context,
        groupId: Long,
        forceSpeed: Boolean,
    ): List<TvQualityResult> {
        val targets = SagerDatabase.proxyDao.getByGroup(groupId).filter {
            ProfileCatalogPolicy.isEligibleFailoverProfile(it.toFailoverCandidateInfo())
        }
        if (targets.isEmpty()) return emptyList()
        val results = mutableListOf<TvQualityResult>()
        val speedEnabled = measureSpeedEnabled(context)
        val interval = intervalMinutes(context)
        val vpnConnected = DataStore.serviceState == BaseService.State.Connected

        try {
            targets.forEachIndexed { index, profile ->
                currentProgress = ProfileQualityMonitorProgress(
                    groupId = groupId,
                    completed = index,
                    total = targets.size,
                    currentProfileName = profile.displayName(),
                    stage = "PROBE",
                )
                notifyListeners(context)
                val resolved = probeSingleProfile(
                    profile = profile,
                    vpnConnected = vpnConnected,
                    speedEnabled = speedEnabled,
                    forceSpeed = forceSpeed,
                    intervalMinutes = interval,
                )
                results.add(resolved)
                persistSingleProfileOutcome(profile.id, resolved)
                delay(if (vpnConnected) 250L else 60L)
            }
            markGroupChecked(context, groupId)
            if (TvAutoFailoverPreferences.enabled && TvAutoFailoverPreferences.smartRankingEnabled) {
                TvAutoFailoverCoordinator.reRankCheckedProfiles()
            }
            GroupManager.postReload(groupId)
        } finally {
            currentProgress = null
            notifyListeners(context)
        }
        return results
    }

    private suspend fun probeSingleProfile(
        profile: ProxyEntity,
        vpnConnected: Boolean,
        speedEnabled: Boolean,
        forceSpeed: Boolean,
        intervalMinutes: Int,
    ): TvQualityResult {
        var quality: TvQualityResult? = null
        val outcome = worker.check(profile.id, TvGroupQuality.PROFILE_LIMIT_MS) {
            runBlocking {
                val tcp = if (!vpnConnected && profile.requireBean().canTCPing()) {
                    runCatching { TvDiagnostics.tcp(profile) }.getOrNull()
                } else null
                val samples = mutableListOf<Int>()
                var failure: SubscriptionFailureCategory? = null
                repeat(TvGroupQuality.SAMPLES) {
                    try {
                        val rtt = TvDiagnostics.url(profile)
                        samples.add(rtt)
                        ProfileQualityStore.recordProbeResult(profile.id, available = true, latencyMs = rtt, tcpMs = tcp)
                    } catch (error: Exception) {
                        if (error is CancellationException) throw error
                        samples.add(-1)
                        failure = SubscriptionFailureCategory.fromThrowable(error)
                        ProfileQualityStore.recordProbeResult(
                            profile.id,
                            available = false,
                            latencyMs = -1,
                            tcpMs = tcp,
                            failureCategory = failure?.name,
                        )
                    }
                }
                val q = TvQualityResult(profile.id, samples, tcp, failure, System.currentTimeMillis())
                if (q.successes > 0) {
                    ProfileQualityStore.recordProbeResult(
                        profile.id,
                        available = true,
                        latencyMs = q.medianMs,
                        spreadMs = q.spreadMs,
                        tcpMs = tcp,
                    )
                }
                quality = q
                ConnectionTestResult(profile.id, System.currentTimeMillis(), 0)
            }
        }
        val resolved = if (outcome.available && quality != null) {
            quality!!
        } else {
            val failCat = outcome.category ?: SubscriptionFailureCategory.TIMEOUT
            ProfileQualityStore.recordProbeResult(profile.id, available = false, latencyMs = -1, failureCategory = failCat.name)
            TvQualityResult(profile.id, List(TvGroupQuality.SAMPLES) { -1 }, null, failCat, System.currentTimeMillis())
        }
        val existing = ProfileQualityStore.read(profile.id)
        var measuredSpeedBps = existing?.ewmaRxBps ?: 0L
        if (ProfileQualityMonitorPolicy.shouldRunSpeedProbe(
                stats = existing,
                passedUrlProbe = resolved.successes > 0,
                measureSpeedEnabled = speedEnabled,
                forceSpeed = forceSpeed,
                nowMs = System.currentTimeMillis(),
                intervalMinutes = intervalMinutes,
            )
        ) {
            val speed = SpeedTestInstance(profile).measure()
            if (speed != null && speed.bytesPerSecond > 0L) {
                measuredSpeedBps = speed.bytesPerSecond
                ProfileQualityStore.recordBandwidth(
                    profileId = profile.id,
                    rxRateBps = speed.bytesPerSecond,
                    txRateBps = 0L,
                    deltaRxBytes = speed.bytesTransferred,
                    deltaTxBytes = 0L,
                )
            }
        }
        val tunedReport = ByeDpiAutoTuner.maybeAutoTuneSlowOrBlockedProfile(
            profile = profile,
            directPassed = resolved.successes > 0,
            directLatencyMs = resolved.medianMs,
            directSpeedBps = measuredSpeedBps,
        )
        if (tunedReport != null && tunedReport.decision.chosenLatencyMs > 0) {
            return TvQualityResult(
                profile.id,
                listOf(tunedReport.decision.chosenLatencyMs),
                resolved.tcpMs,
                null,
                System.currentTimeMillis(),
            )
        }
        return resolved
    }

    private fun persistSingleProfileOutcome(profileId: Long, result: TvQualityResult) {
        runCatching {
            val fresh = SagerDatabase.proxyDao.getById(profileId) ?: return
            fresh.status = if (result.successes > 0) 1 else 2
            fresh.ping = if (result.successes > 0) result.medianMs else 0
            fresh.error = if (result.successes == TvGroupQuality.SAMPLES) null else result.failure?.code
            SagerDatabase.proxyDao.updateProxy(fresh)
        }
    }

    private fun notifyListeners(context: Context) {
        val progress = currentProgress
        listeners.forEach { runCatching { it(progress) } }
        runCatching {
            context.sendBroadcast(
                Intent(ACTION_PROGRESS).setPackage(context.packageName),
                "${context.packageName}.SERVICE",
            )
        }
    }

    private val repairAttemptMs = ConcurrentHashMap<Long, Long>()
    private const val REPAIR_COOLDOWN_MS = 15L * 60_000L

    /**
     * Non-blocking background DPI self-repair after a failover drop: runs ByeDpiAutoTuner
     * in an isolated sandbox without interrupting the live backup VPN session.
     */
    fun scheduleSelfRepairForFailedProfile(context: Context, failedProfileId: Long) {
        if (!DataStore.autoByeDpiRepair || failedProfileId <= 0L) return
        val now = System.currentTimeMillis()
        val prev = repairAttemptMs[failedProfileId] ?: 0L
        if (now - prev < REPAIR_COOLDOWN_MS) return
        repairAttemptMs[failedProfileId] = now
        val appContext = context.applicationContext ?: context
        scope.launch {
            if (!hasInternetCapability(appContext)) return@launch
            if (!runMutex.tryLock()) return@launch
            try {
                val entity = SagerDatabase.proxyDao.getById(failedProfileId) ?: return@launch
                val bean = runCatching { entity.requireBean() }.getOrNull() ?: return@launch
                if (!ByeDpiPresets.supportsByeDpiBean(bean)) return@launch
                val report = ByeDpiAutoTuner.tuneProfile(entity, quickMode = true)
                val chosen = report?.decision?.chosenModeOrPresetId
                val latency = report?.decision?.chosenLatencyMs ?: -1
                if (chosen != null && chosen != ByeDpiPresets.MODE_OFF && latency > 0) {
                    ProfileQualityStore.recordProbeResult(
                        profileId = failedProfileId,
                        available = true,
                        latencyMs = latency,
                        nowMs = System.currentTimeMillis(),
                    )
                    io.nekohasekai.sagernet.ui.diagnostics.DiagnosticTimeline.record(
                        "AUTO_REPAIR",
                        "TUNED_$chosen",
                        failedProfileId,
                        "ByeDPI auto-repair succeeded (${latency}ms)",
                        process = "bg",
                    )
                    GroupManager.postReload(entity.groupId)
                }
            } catch (c: CancellationException) {
                throw c
            } catch (_: Throwable) {
            } finally {
                runMutex.unlock()
            }
        }
    }

    private fun hasInternetCapability(context: Context): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
        return if (Build.VERSION.SDK_INT >= 23) {
            val active = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(active) ?: return false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        } else {
            @Suppress("DEPRECATION")
            cm.activeNetworkInfo?.isConnected == true
        }
    }
}
