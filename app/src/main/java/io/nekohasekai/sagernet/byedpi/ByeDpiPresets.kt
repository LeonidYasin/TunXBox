package io.nekohasekai.sagernet.byedpi

import android.content.Context
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.fmt.AbstractBean
import io.nekohasekai.sagernet.fmt.hysteria.HysteriaBean
import io.nekohasekai.sagernet.fmt.internal.ChainBean
import io.nekohasekai.sagernet.fmt.mieru.MieruBean
import io.nekohasekai.sagernet.fmt.naive.NaiveBean
import io.nekohasekai.sagernet.fmt.shadowsocks.ShadowsocksBean
import io.nekohasekai.sagernet.fmt.socks.SOCKSBean
import io.nekohasekai.sagernet.fmt.ssh.SSHBean
import io.nekohasekai.sagernet.fmt.trojan_go.TrojanGoBean
import io.nekohasekai.sagernet.fmt.tuic.TuicBean
import io.nekohasekai.sagernet.fmt.v2ray.StandardV2RayBean
import io.nekohasekai.sagernet.fmt.wireguard.WireGuardBean
import io.nekohasekai.sagernet.utils.AppLanguage
import moe.matsuri.nb4a.proxy.anytls.AnyTLSBean
import moe.matsuri.nb4a.proxy.config.ConfigBean
import moe.matsuri.nb4a.proxy.shadowtls.ShadowTLSBean

data class ByeDpiPreset(
    val id: String,
    val labelRu: String,
    val shortLabel: String,
    val summaryRu: String,
    val args: List<String>,
    val labelResId: Int = 0,
    val shortLabelResId: Int = 0,
    val summaryResId: Int = 0,
) {
    fun localizedLabel(context: Context? = null): String =
        if (labelResId != 0) AppLanguage.string(context, labelResId) { labelRu } else labelRu

    fun localizedShortLabel(context: Context? = null): String =
        if (shortLabelResId != 0) AppLanguage.string(context, shortLabelResId) { shortLabel } else shortLabel

    fun localizedSummary(context: Context? = null): String =
        if (summaryResId != 0) AppLanguage.string(context, summaryResId) { summaryRu } else summaryRu
}

data class ByeDpiServiceSpec(
    val port: Int,
    val presetId: String,
    val args: List<String>,
)

data class ByeDpiCandidateBenchmark(
    val modeOrPresetId: String,
    val available: Boolean,
    val latencyMs: Int,
    val speedBps: Long,
    val bytesTransferred: Long = 0L,
    val error: String? = null,
)

data class ByeDpiTuneDecision(
    val chosenModeOrPresetId: String,
    val chosenLatencyMs: Int,
    val chosenSpeedBps: Long,
    val baselineAvailable: Boolean,
    val baselineLatencyMs: Int,
    val baselineSpeedBps: Long,
    val candidatesTested: Int,
    val workingCandidates: Int,
)

/**
 * Pure JVM ByeDPI preset catalog and protocol compatibility rules (`ciadpi` v0.17.3).
 */
object ByeDpiPresets {
    const val MODE_OFF = "off"
    const val MODE_AUTO = "auto"

    const val STANDALONE_HOST = "byedpi.local"
    const val STANDALONE_PORT = 1080
    const val DEFAULT_STANDALONE_PRESET_ID = "tls_split"

    val PRESETS: List<ByeDpiPreset> = listOf(
        ByeDpiPreset(
            id = "tls_split",
            labelRu = "TLS Record + SNI Split",
            shortLabel = "TLS Split",
            summaryRu = "RFC-compliant TLS record and SNI splitting (no packet distortion)",
            args = listOf("-r", "1+s", "-s", "1+s", "-M", "h,d"),
            shortLabelResId = R.string.byedpi_preset_tls_split_short,
            summaryResId = R.string.byedpi_preset_tls_split_summary,
        ),
        ByeDpiPreset(
            id = "tlsrec_multisplit",
            labelRu = "TLS Record + Multi-Split",
            shortLabel = "Multi-SNI",
            summaryRu = "Dual fragmentation of SNI and TLS record without OOB/decoy",
            args = listOf("-r", "1+s", "-s", "1+s", "-s", "5+s", "-M", "h,d"),
            summaryResId = R.string.byedpi_preset_tlsrec_multisplit_summary,
        ),
        ByeDpiPreset(
            id = "split_disorder",
            labelRu = "Split + Disorder",
            shortLabel = "Disorder",
            summaryRu = "ClientHello fragment reordering",
            args = listOf("-d", "1", "-s", "1+s", "-M", "h,d"),
            summaryResId = R.string.byedpi_preset_split_disorder_summary,
        ),
        ByeDpiPreset(
            id = "oob_disorder",
            labelRu = "Disoob + TLSRec (TCP Compat)",
            shortLabel = "Disoob",
            summaryRu = "OOB segmentation for strict TCP paths (some hosts may reject)",
            args = listOf("-q", "1", "-s", "2+s", "-r", "1+s", "-M", "h,d"),
            labelResId = R.string.byedpi_preset_oob_disorder_label,
            summaryResId = R.string.byedpi_preset_oob_disorder_summary,
        ),
        ByeDpiPreset(
            id = "fake_tls_disorder",
            labelRu = "Fake TLS + Disorder (TTL 8)",
            shortLabel = "Fake-TTL8",
            summaryRu = "Decoy ClientHello with TTL 8 and fragment reordering",
            args = listOf("-d", "1", "-f", "-1", "-t", "8", "-Q", "rand", "-s", "1+s", "-M", "h,d"),
            summaryResId = R.string.byedpi_preset_fake_tls_disorder_summary,
        ),
        ByeDpiPreset(
            id = "fake_tls_aggressive",
            labelRu = "Fake TLS (TTL 6) + OOB",
            shortLabel = "Fake+OOB",
            summaryRu = "Enhanced TCP segmentation (decoy SNI + OOB)",
            args = listOf("-r", "3+s", "-d", "1+s", "-o", "1", "-f", "-1", "-t", "6", "-n", "www.googlevideo.com", "-M", "h,d"),
            summaryResId = R.string.byedpi_preset_fake_tls_aggressive_summary,
        ),
        ByeDpiPreset(
            id = "multi_split_drop_sack",
            labelRu = "Multi-Split + Fake + Drop SACK",
            shortLabel = "Multi+SACK",
            summaryRu = "Multi-split + TTL 5 + SACK drop",
            args = listOf("-s", "1", "-s", "2+s", "-d", "3+s", "-f", "-1", "-t", "5", "-Q", "rand,orig", "-Y", "-M", "h,d"),
            summaryResId = R.string.byedpi_preset_multi_split_drop_sack_summary,
        ),
    )

    private val byId = PRESETS.associateBy { it.id }

    fun findPreset(id: String?): ByeDpiPreset? = id?.let { byId[it] }

    fun defaultStandalonePreset(): ByeDpiPreset = byId.getValue(DEFAULT_STANDALONE_PRESET_ID)

    fun isStandaloneByeDpiBean(bean: AbstractBean?): Boolean {
        return bean is SOCKSBean && bean.serverAddress.equals(STANDALONE_HOST, ignoreCase = true)
    }

    /**
     * TCP-based outbounds benefit from local `ciadpi` SOCKS5 TCP desync detour.
     * QUIC/UDP-only protocols (Hysteria, TUIC, WireGuard) and external plugins are excluded.
     */
    fun supportsByeDpiBean(bean: AbstractBean?): Boolean {
        if (bean == null) return false
        if (isStandaloneByeDpiBean(bean)) return true
        return when (bean) {
            is HysteriaBean,
            is TuicBean,
            is WireGuardBean,
            is SSHBean,
            is ConfigBean,
            is ChainBean,
            is TrojanGoBean,
            is MieruBean,
            is NaiveBean,
            -> false
            is StandardV2RayBean,
            is ShadowsocksBean,
            is ShadowTLSBean,
            is AnyTLSBean,
            is SOCKSBean,
            -> true
            else -> false
        }
    }

    fun resolveEffectivePresetId(
        configuredMode: String?,
        autoPickedPresetId: String?,
        isStandalone: Boolean,
    ): String? {
        return when (configuredMode) {
            null, "", MODE_OFF -> if (isStandalone) DEFAULT_STANDALONE_PRESET_ID else null
            MODE_AUTO -> when {
                autoPickedPresetId == MODE_OFF -> if (isStandalone) DEFAULT_STANDALONE_PRESET_ID else null
                byId.containsKey(autoPickedPresetId) -> autoPickedPresetId
                else -> if (isStandalone) DEFAULT_STANDALONE_PRESET_ID else null
            }
            else -> if (byId.containsKey(configuredMode)) configuredMode else {
                if (isStandalone) DEFAULT_STANDALONE_PRESET_ID else null
            }
        }
    }
}

/**
 * Pure JVM selection policy that picks direct vs the fastest working ByeDPI preset
 * based on verified URL reachability and measured download throughput.
 */
object ByeDpiAutoTunerPolicy {
    private const val MIN_SWITCH_IMPROVEMENT_RATIO = 1.12
    private const val MIN_SPEED_GAIN_BYTES_PER_SEC = 64L * 1024L // >= 512 Kbps gain if direct works

    fun chooseBest(
        benchmarks: List<ByeDpiCandidateBenchmark>,
        isStandalone: Boolean = false,
    ): ByeDpiTuneDecision? {
        if (benchmarks.isEmpty()) return null
        val baseline = benchmarks.firstOrNull { it.modeOrPresetId == ByeDpiPresets.MODE_OFF }
        val working = benchmarks.filter { it.available && (!isStandalone || it.modeOrPresetId != ByeDpiPresets.MODE_OFF) }
        if (working.isEmpty()) {
            return ByeDpiTuneDecision(
                chosenModeOrPresetId = if (isStandalone) {
                    ByeDpiPresets.DEFAULT_STANDALONE_PRESET_ID
                } else {
                    ByeDpiPresets.MODE_OFF
                },
                chosenLatencyMs = -1,
                chosenSpeedBps = 0L,
                baselineAvailable = baseline?.available == true,
                baselineLatencyMs = baseline?.latencyMs ?: -1,
                baselineSpeedBps = baseline?.speedBps ?: 0L,
                candidatesTested = benchmarks.size,
                workingCandidates = 0,
            )
        }

        val ranked = working.sortedWith(
            compareByDescending<ByeDpiCandidateBenchmark> { it.speedBps > 0L }
                .thenByDescending { it.speedBps }
                .thenBy { if (it.latencyMs > 0) it.latencyMs else Int.MAX_VALUE }
                .thenBy { it.modeOrPresetId != ByeDpiPresets.MODE_OFF }
        )

        var chosen = ranked.first()
        if (!isStandalone && baseline != null && baseline.available && chosen.modeOrPresetId != ByeDpiPresets.MODE_OFF) {
            val keepsDirect = when {
                baseline.speedBps > 0L && chosen.speedBps > 0L -> {
                    chosen.speedBps < (baseline.speedBps * MIN_SWITCH_IMPROVEMENT_RATIO).toLong() ||
                        (chosen.speedBps - baseline.speedBps) < MIN_SPEED_GAIN_BYTES_PER_SEC
                }
                baseline.speedBps > 0L && chosen.speedBps <= 0L -> true
                baseline.speedBps <= 0L && chosen.speedBps <= 0L -> true // both only passed URL ping; don't add overhead unnecessarily
                else -> false
            }
            if (keepsDirect) {
                chosen = baseline
            }
        }

        return ByeDpiTuneDecision(
            chosenModeOrPresetId = chosen.modeOrPresetId,
            chosenLatencyMs = chosen.latencyMs,
            chosenSpeedBps = chosen.speedBps,
            baselineAvailable = baseline?.available == true,
            baselineLatencyMs = baseline?.latencyMs ?: -1,
            baselineSpeedBps = baseline?.speedBps ?: 0L,
            candidatesTested = benchmarks.size,
            workingCandidates = working.size,
        )
    }
}
