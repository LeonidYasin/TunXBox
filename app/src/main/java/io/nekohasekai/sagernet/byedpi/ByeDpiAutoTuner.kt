package io.nekohasekai.sagernet.byedpi

import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.bg.proto.SpeedTestInstance
import io.nekohasekai.sagernet.bg.proto.TestInstance
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.database.SagerDatabase
import io.nekohasekai.sagernet.group.SubscriptionFailureCategory
import io.nekohasekai.sagernet.ui.tv.ProfileQualityStore
import io.nekohasekai.sagernet.utils.AppLanguage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

data class ByeDpiTuneProgress(
    val completed: Int,
    val total: Int,
    val currentLabel: String,
    val lastCandidate: ByeDpiCandidateBenchmark? = null,
)

data class ByeDpiTuneReport(
    val profileId: Long,
    val profileName: String,
    val decision: ByeDpiTuneDecision,
    val benchmarks: List<ByeDpiCandidateBenchmark>,
)

/**
 * Benchmarks direct connection vs ByeDPI presets (`UrlTest` + real `SpeedTestInstance` throughput),
 * picks the fastest reliable configuration, and persists results into [ByeDpiProfileStore] and [ProfileQualityStore].
 */
object ByeDpiAutoTuner {
    /** Throttle threshold below which background quality checks try ByeDPI presets (~4 Mbps). */
    const val BACKGROUND_SLOW_THRESHOLD_BPS = 512L * 1024L

    val QUICK_PRESET_IDS: List<String> = listOf(
        "tls_split",
        "tlsrec_multisplit",
        "split_disorder",
        "oob_disorder",
        "fake_tls_disorder",
    )

    suspend fun tuneProfile(
        profile: ProxyEntity,
        quickMode: Boolean = false,
        onProgress: ((ByeDpiTuneProgress) -> Unit)? = null,
    ): ByeDpiTuneReport? = withContext(Dispatchers.IO) {
        val bean = runCatching { profile.requireBean() }.getOrNull() ?: return@withContext null
        if (!ByeDpiPresets.supportsByeDpiBean(bean)) return@withContext null

        val isStandalone = ByeDpiPresets.isStandaloneByeDpiBean(bean)
        val candidatePresets = if (quickMode) {
            ByeDpiPresets.PRESETS.filter { it.id in QUICK_PRESET_IDS }
        } else {
            ByeDpiPresets.PRESETS
        }
        val candidates = buildList {
            if (!isStandalone) add(ByeDpiPresets.MODE_OFF)
            candidatePresets.forEach { add(it.id) }
        }

        val benchmarks = ArrayList<ByeDpiCandidateBenchmark>(candidates.size)
        val url = DataStore.connectionTestURL

        candidates.forEachIndexed { index, candidateId ->
            currentCoroutineContext().ensureActive()
            val label = if (candidateId == ByeDpiPresets.MODE_OFF) {
                AppLanguage.appString(R.string.byedpi_direct_none_hint) { "Direct (without ByeDPI)" }
            } else {
                ByeDpiPresets.findPreset(candidateId)?.localizedLabel() ?: candidateId
            }
            onProgress?.invoke(ByeDpiTuneProgress(index, candidates.size, label, benchmarks.lastOrNull()))

            val benchmark = probeCandidate(profile, candidateId, url)
            benchmarks.add(benchmark)
        }

        val decision = ByeDpiAutoTunerPolicy.chooseBest(benchmarks, isStandalone = isStandalone)
            ?: return@withContext null

        ByeDpiProfileStore.recordAutoTuneDecision(profile.id, decision)

        if (decision.chosenLatencyMs > 0) {
            ProfileQualityStore.recordProbeResult(
                profileId = profile.id,
                available = true,
                latencyMs = decision.chosenLatencyMs,
            )
            runCatching {
                val fresh = SagerDatabase.proxyDao.getById(profile.id)
                if (fresh != null) {
                    fresh.status = 1
                    fresh.ping = decision.chosenLatencyMs
                    fresh.error = null
                    SagerDatabase.proxyDao.updateProxy(fresh)
                }
            }
        }
        if (decision.chosenSpeedBps > 0L) {
            ProfileQualityStore.recordBandwidth(
                profileId = profile.id,
                rxRateBps = decision.chosenSpeedBps,
                txRateBps = 0L,
                deltaRxBytes = 0L,
                deltaTxBytes = 0L,
            )
        }

        onProgress?.invoke(
            ByeDpiTuneProgress(
                candidates.size,
                candidates.size,
                AppLanguage.appString(R.string.byedpi_tune_done_progress) { "Done" },
                benchmarks.lastOrNull(),
            ),
        )

        ByeDpiTuneReport(
            profileId = profile.id,
            profileName = profile.displayName(),
            decision = decision,
            benchmarks = benchmarks,
        )
    }

    /**
     * Triggered during background quality checks when a TCP profile either failed directly or appears
     * ISP-throttled (`<= 512 KB/s`) or already uses `AUTO` without a recent benchmark.
     */
    suspend fun maybeAutoTuneSlowOrBlockedProfile(
        profile: ProxyEntity,
        directPassed: Boolean,
        directLatencyMs: Int,
        directSpeedBps: Long,
        nowMs: Long = System.currentTimeMillis(),
    ): ByeDpiTuneReport? {
        if (!ByeDpiProfileStore.isAutoTuneInBackgroundEnabled()) return null
        val bean = runCatching { profile.requireBean() }.getOrNull() ?: return null
        if (!ByeDpiPresets.supportsByeDpiBean(bean)) return null

        val cfg = ByeDpiProfileStore.getConfig(profile.id)
        val recentlyTuned = cfg.lastTunedAtMs > 0L && (nowMs - cfg.lastTunedAtMs) < 6L * 3600_000L
        if (recentlyTuned) return null

        // Respect explicit manual fixed preset chosen by user unless user chose AUTO or OFF stalled.
        val isFixedManual = cfg.mode != ByeDpiPresets.MODE_OFF && cfg.mode != ByeDpiPresets.MODE_AUTO
        if (isFixedManual) return null

        val needsRecovery = !directPassed
        val needsUnthrottle = directPassed && directSpeedBps in 1L..BACKGROUND_SLOW_THRESHOLD_BPS
        val needsInitialAuto = cfg.mode == ByeDpiPresets.MODE_AUTO && cfg.autoPickedPresetId == null
        if (!needsRecovery && !needsUnthrottle && !needsInitialAuto) return null

        val url = DataStore.connectionTestURL
        val baseline = ByeDpiCandidateBenchmark(
            modeOrPresetId = ByeDpiPresets.MODE_OFF,
            available = directPassed,
            latencyMs = directLatencyMs,
            speedBps = directSpeedBps,
        )
        val benchmarks = mutableListOf<ByeDpiCandidateBenchmark>()
        val isStandalone = ByeDpiPresets.isStandaloneByeDpiBean(bean)
        if (!isStandalone) benchmarks.add(baseline)

        for (presetId in QUICK_PRESET_IDS) {
            currentCoroutineContext().ensureActive()
            benchmarks.add(probeCandidate(profile, presetId, url))
        }

        val decision = ByeDpiAutoTunerPolicy.chooseBest(benchmarks, isStandalone = isStandalone) ?: return null
        ByeDpiProfileStore.recordAutoTuneDecision(profile.id, decision, nowMs)
        if (decision.chosenSpeedBps > 0L) {
            ProfileQualityStore.recordBandwidth(
                profileId = profile.id,
                rxRateBps = decision.chosenSpeedBps,
                txRateBps = 0L,
                deltaRxBytes = 0L,
                deltaTxBytes = 0L,
            )
        }
        if (decision.chosenLatencyMs > 0) {
            ProfileQualityStore.recordProbeResult(
                profileId = profile.id,
                available = true,
                latencyMs = decision.chosenLatencyMs,
            )
        }
        return ByeDpiTuneReport(profile.id, profile.displayName(), decision, benchmarks)
    }

    private suspend fun probeCandidate(
        profile: ProxyEntity,
        modeOrPresetId: String,
        url: String,
    ): ByeDpiCandidateBenchmark {
        var latency = -1
        var errLabel: String? = null
        try {
            latency = TestInstance(
                profile = profile,
                link = url,
                timeout = 3_500,
                byeDpiOverridePresetId = modeOrPresetId,
            ).doTest()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (t: Throwable) {
            errLabel = SubscriptionFailureCategory.fromThrowable(t).code
        }

        if (latency <= 0) {
            return ByeDpiCandidateBenchmark(
                modeOrPresetId = modeOrPresetId,
                available = false,
                latencyMs = -1,
                speedBps = 0L,
                error = errLabel ?: "TIMEOUT",
            )
        }

        val speed = runCatching {
            SpeedTestInstance(
                profile = profile,
                byeDpiOverridePresetId = modeOrPresetId,
            ).measure()
        }.getOrElse {
            if (it is CancellationException) throw it
            null
        }

        return ByeDpiCandidateBenchmark(
            modeOrPresetId = modeOrPresetId,
            available = true,
            latencyMs = latency,
            speedBps = speed?.bytesPerSecond ?: 0L,
            bytesTransferred = speed?.bytesTransferred ?: 0L,
        )
    }

    fun formatReportSummary(report: ByeDpiTuneReport): String {
        val chosen = report.decision.chosenModeOrPresetId
        val chosenLabel = if (chosen == ByeDpiPresets.MODE_OFF) {
            AppLanguage.appString(R.string.byedpi_tune_chosen_direct) { "Direct (ByeDPI offered no gain)" }
        } else {
            ByeDpiPresets.findPreset(chosen)?.localizedLabel() ?: chosen
        }
        val speedStr = ByeDpiProfileStore.formatMbpsShort(report.decision.chosenSpeedBps)
            ?: AppLanguage.appString(R.string.byedpi_tune_speed_na) { "speed n/a" }
        val baseStr = ByeDpiProfileStore.formatMbpsShort(report.decision.baselineSpeedBps)
        val sb = StringBuilder()
        sb.append(
            AppLanguage.appString(R.string.byedpi_tune_selected_line, chosenLabel, speedStr) {
                "Selected: $chosenLabel • $speedStr"
            },
        )
        if (report.decision.chosenLatencyMs > 0) {
            sb.append(
                AppLanguage.appString(R.string.byedpi_tune_latency_suffix, report.decision.chosenLatencyMs) {
                    " (${report.decision.chosenLatencyMs} ms)"
                },
            )
        }
        if (baseStr != null && chosen != ByeDpiPresets.MODE_OFF) {
            sb.append(
                AppLanguage.appString(R.string.byedpi_tune_baseline_speed, baseStr) {
                    "\nWithout ByeDPI: $baseStr"
                },
            )
        } else if (!report.decision.baselineAvailable && report.decision.workingCandidates > 0) {
            sb.append(
                AppLanguage.appString(R.string.byedpi_tune_recovered_line) {
                    "\nDirect profile did not respond; ByeDPI restored connectivity."
                },
            )
        }
        sb.append(
            AppLanguage.appString(R.string.byedpi_tune_candidates_header) {
                "\n\nCandidate results:"
            },
        )
        report.benchmarks.forEach { b ->
            val name = if (b.modeOrPresetId == ByeDpiPresets.MODE_OFF) {
                AppLanguage.appString(R.string.byedpi_direct_short) { "Direct" }
            } else {
                ByeDpiPresets.findPreset(b.modeOrPresetId)?.localizedShortLabel() ?: b.modeOrPresetId
            }
            val result = if (!b.available) {
                val errDetail = b.error ?: AppLanguage.appString(R.string.byedpi_tune_unavailable) { "unavailable" }
                AppLanguage.appString(R.string.byedpi_tune_error_entry, errDetail) { "error ($errDetail)" }
            } else {
                val sp = ByeDpiProfileStore.formatMbpsShort(b.speedBps)
                    ?: AppLanguage.appString(R.string.byedpi_tune_speed_na) { "speed n/a" }
                AppLanguage.appString(R.string.byedpi_tune_ok_entry, sp, b.latencyMs) { "$sp · ${b.latencyMs} ms" }
            }
            sb.append("\n• ").append(name).append(": ").append(result)
        }
        return sb.toString()
    }
}
