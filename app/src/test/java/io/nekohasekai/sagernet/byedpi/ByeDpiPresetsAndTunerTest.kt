package io.nekohasekai.sagernet.byedpi

import io.nekohasekai.sagernet.bg.proto.SpeedTestInstance
import io.nekohasekai.sagernet.fmt.hysteria.HysteriaBean
import io.nekohasekai.sagernet.fmt.shadowsocks.ShadowsocksBean
import io.nekohasekai.sagernet.fmt.socks.SOCKSBean
import io.nekohasekai.sagernet.fmt.tuic.TuicBean
import io.nekohasekai.sagernet.fmt.v2ray.VMessBean
import io.nekohasekai.sagernet.fmt.wireguard.WireGuardBean
import moe.matsuri.nb4a.proxy.config.ConfigBean
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ByeDpiPresetsAndTunerTest {

    @Test
    fun `presets catalog has unique ids and valid ciadpi arguments`() {
        val ids = ByeDpiPresets.PRESETS.map { it.id }
        assertEquals(ids.size, ids.toSet().size)
        assertTrue(ByeDpiPresets.PRESETS.size >= 5)
        ByeDpiPresets.PRESETS.forEach { preset ->
            assertTrue(preset.id.isNotBlank())
            assertTrue(preset.labelRu.isNotBlank())
            assertTrue(preset.shortLabel.isNotBlank())
            assertTrue(preset.args.isNotEmpty())
        }
        assertEquals(ByeDpiPresets.DEFAULT_STANDALONE_PRESET_ID, "tls_split")
        assertNotNull(ByeDpiPresets.findPreset(ByeDpiPresets.DEFAULT_STANDALONE_PRESET_ID))
        assertNotNull(ByeDpiPresets.findPreset("tlsrec_multisplit"))
    }

    @Test
    fun `supportsByeDpiBean distinguishes TCP and UDP or QUIC protocols`() {
        val vless = VMessBean().apply { serverAddress = "vpn.example.com" }
        val ss = ShadowsocksBean().apply { serverAddress = "ss.example.com" }
        val socks = SOCKSBean().apply { serverAddress = "10.0.0.1" }
        val standalone = SOCKSBean().apply {
            serverAddress = ByeDpiPresets.STANDALONE_HOST
            serverPort = ByeDpiPresets.STANDALONE_PORT
        }
        val hysteria = HysteriaBean()
        val tuic = TuicBean()
        val wg = WireGuardBean()
        val raw = ConfigBean()

        assertTrue(ByeDpiPresets.supportsByeDpiBean(vless))
        assertTrue(ByeDpiPresets.supportsByeDpiBean(ss))
        assertTrue(ByeDpiPresets.supportsByeDpiBean(socks))
        assertTrue(ByeDpiPresets.supportsByeDpiBean(standalone))
        assertTrue(ByeDpiPresets.isStandaloneByeDpiBean(standalone))
        assertFalse(ByeDpiPresets.isStandaloneByeDpiBean(socks))

        assertFalse(ByeDpiPresets.supportsByeDpiBean(hysteria))
        assertFalse(ByeDpiPresets.supportsByeDpiBean(tuic))
        assertFalse(ByeDpiPresets.supportsByeDpiBean(wg))
        assertFalse(ByeDpiPresets.supportsByeDpiBean(raw))
        assertFalse(ByeDpiPresets.supportsByeDpiBean(null))
    }

    @Test
    fun `resolveEffectivePresetId handles OFF, AUTO, explicit preset, and standalone fallback`() {
        assertNull(ByeDpiPresets.resolveEffectivePresetId(ByeDpiPresets.MODE_OFF, null, isStandalone = false))
        assertNull(ByeDpiPresets.resolveEffectivePresetId(ByeDpiPresets.MODE_AUTO, null, isStandalone = false))
        assertNull(ByeDpiPresets.resolveEffectivePresetId(ByeDpiPresets.MODE_AUTO, ByeDpiPresets.MODE_OFF, isStandalone = false))
        assertEquals(
            "oob_disorder",
            ByeDpiPresets.resolveEffectivePresetId(ByeDpiPresets.MODE_AUTO, "oob_disorder", isStandalone = false),
        )
        assertEquals(
            "fake_tls_disorder",
            ByeDpiPresets.resolveEffectivePresetId("fake_tls_disorder", null, isStandalone = false),
        )
        assertNull(ByeDpiPresets.resolveEffectivePresetId("nonexistent", null, isStandalone = false))

        // Standalone local ByeDPI always resolves to a valid preset instead of OFF.
        assertEquals(
            ByeDpiPresets.DEFAULT_STANDALONE_PRESET_ID,
            ByeDpiPresets.resolveEffectivePresetId(ByeDpiPresets.MODE_OFF, null, isStandalone = true),
        )
        assertEquals(
            "tls_split",
            ByeDpiPresets.resolveEffectivePresetId("tls_split", null, isStandalone = true),
        )
    }

    @Test
    fun `auto tuner picks working ByeDPI preset when direct is blocked and ranks by speed`() {
        val decision = ByeDpiAutoTunerPolicy.chooseBest(
            listOf(
                ByeDpiCandidateBenchmark(ByeDpiPresets.MODE_OFF, available = false, latencyMs = -1, speedBps = 0L),
                ByeDpiCandidateBenchmark("tls_split", available = true, latencyMs = 80, speedBps = 600_000L),
                ByeDpiCandidateBenchmark("oob_disorder", available = true, latencyMs = 110, speedBps = 3_200_000L),
                ByeDpiCandidateBenchmark("fake_tls_disorder", available = true, latencyMs = 70, speedBps = 1_500_000L),
            ),
        )
        assertNotNull(decision)
        assertEquals("oob_disorder", decision!!.chosenModeOrPresetId)
        assertEquals(3_200_000L, decision.chosenSpeedBps)
        assertFalse(decision.baselineAvailable)
        assertEquals(3, decision.workingCandidates)
    }

    @Test
    fun `auto tuner switches away from ISP-throttled direct when ByeDPI boosts throughput significantly`() {
        val decision = ByeDpiAutoTunerPolicy.chooseBest(
            listOf(
                ByeDpiCandidateBenchmark(ByeDpiPresets.MODE_OFF, available = true, latencyMs = 60, speedBps = 250_000L),
                ByeDpiCandidateBenchmark("tls_split", available = true, latencyMs = 65, speedBps = 260_000L),
                ByeDpiCandidateBenchmark("fake_tls_aggressive", available = true, latencyMs = 75, speedBps = 2_400_000L),
            ),
        )
        assertNotNull(decision)
        assertEquals("fake_tls_aggressive", decision!!.chosenModeOrPresetId)
        assertEquals(2_400_000L, decision.chosenSpeedBps)
        assertEquals(250_000L, decision.baselineSpeedBps)
    }

    @Test
    fun `auto tuner keeps direct when direct already runs fast and preset gain is negligible`() {
        val decision = ByeDpiAutoTunerPolicy.chooseBest(
            listOf(
                ByeDpiCandidateBenchmark(ByeDpiPresets.MODE_OFF, available = true, latencyMs = 45, speedBps = 4_000_000L),
                ByeDpiCandidateBenchmark("tls_split", available = true, latencyMs = 48, speedBps = 4_150_000L),
            ),
        )
        assertNotNull(decision)
        assertEquals(ByeDpiPresets.MODE_OFF, decision!!.chosenModeOrPresetId)
    }

    @Test
    fun `auto tuner for standalone ByeDPI never falls back to OFF`() {
        val decision = ByeDpiAutoTunerPolicy.chooseBest(
            listOf(
                ByeDpiCandidateBenchmark("tls_split", available = false, latencyMs = -1, speedBps = 0L),
                ByeDpiCandidateBenchmark("oob_disorder", available = false, latencyMs = -1, speedBps = 0L),
            ),
            isStandalone = true,
        )
        assertNotNull(decision)
        assertEquals(ByeDpiPresets.DEFAULT_STANDALONE_PRESET_ID, decision!!.chosenModeOrPresetId)
    }

    @Test
    fun `presets omit rmspace HTTP flag so standard HTTP 204 health checks succeed`() {
        ByeDpiPresets.PRESETS.forEach { preset ->
            val modIndex = preset.args.indexOf("-M")
            if (modIndex >= 0 && modIndex + 1 < preset.args.size) {
                val flags = preset.args[modIndex + 1].split(",")
                assertFalse(
                    "Preset ${preset.id} must not enable 'r' (rmspace), which breaks HTTP/1.1 Host headers",
                    flags.contains("r"),
                )
            }
        }
    }

    @Test
    fun `speed test timeout returns null instead of throwing TimeoutCancellationException`() {
        val timedOut = kotlinx.coroutines.runBlocking {
            SpeedTestInstance.runWithTimeoutOrNull(40L) {
                kotlinx.coroutines.delay(500L)
                error("should have timed out")
            }
        }
        assertNull(timedOut)
    }
}
