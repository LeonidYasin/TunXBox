package io.nekohasekai.sagernet.ui

import io.nekohasekai.sagernet.IPv6Mode
import io.nekohasekai.sagernet.Key
import io.nekohasekai.sagernet.TunImplementation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ConfigPresetAndHelpPolicyTest {

    @Test
    fun ruOptimalPresetUsesSafeRussiaDefaultsAndLocalDirectDns() {
        val plan = ConfigPresetPolicy.presetPlan(SetupPresetId.RU_OPTIMAL)
        assertTrue(plan.ruProtection)
        assertTrue(plan.appMonitorEnabled)
        assertTrue(plan.appMonitorAutoExcludeRu)
        assertTrue(plan.bypassLan)
        assertFalse(plan.bypassLanInCore)
        assertFalse(plan.allowAccess)
        assertEquals("local", plan.directDns)
        assertEquals("https://dns.google/dns-query", plan.remoteDns)
        assertTrue(plan.enableDnsRouting)
        assertEquals(IPv6Mode.DISABLE, plan.ipv6Mode)
        assertEquals(1, plan.trafficSniffing)
        assertEquals(TunImplementation.GVISOR, plan.tunImplementation)
        assertEquals(60, plan.qualityCheckIntervalMinutes)
        assertEquals(WizardFailoverChoice.BEST_FAST, plan.failoverChoice)
    }

    @Test
    fun tvAiVpsAndFullTunnelPresetsConfigureDistinctScenarios() {
        val tv = ConfigPresetPolicy.presetPlan(SetupPresetId.TV_STREAMING)
        assertTrue(tv.ruProtection)
        assertTrue(tv.wakeResetConnections)
        assertEquals(30, tv.qualityCheckIntervalMinutes)

        val ai = ConfigPresetPolicy.presetPlan(SetupPresetId.AI_COMPAT)
        assertTrue(ai.ruProtection)
        assertFalse(ai.enableFakeDns)
        assertTrue(ai.runAiProbe)
        assertEquals(WizardFailoverChoice.AI_VERIFIED, ai.failoverChoice)

        val vps = ConfigPresetPolicy.presetPlan(SetupPresetId.STATIC_EXIT_VPS)
        assertTrue(vps.ruProtection)
        assertTrue(vps.enableExitVps)

        val full = ConfigPresetPolicy.presetPlan(SetupPresetId.FULL_TUNNEL)
        assertFalse(full.ruProtection)
        assertFalse(full.appMonitorEnabled)
        assertTrue(full.bypassLan)
        assertEquals(full.remoteDns, full.directDns)
        assertTrue(full.enableFakeDns)
    }

    @Test
    fun guidedWizardCombinesAnswersCleanly() {
        val tvLanAi = ConfigPresetPolicy.buildGuidedPlan(
            WizardAnswers(
                inRussiaDirectRu = true,
                tvDevice = true,
                shareOverLan = true,
                useStaticExitVps = false,
                failoverChoice = WizardFailoverChoice.AI_VERIFIED,
            ),
        )
        assertTrue(tvLanAi.ruProtection)
        assertTrue(tvLanAi.bypassLan)
        assertTrue(tvLanAi.allowAccess)
        assertTrue(tvLanAi.wakeResetConnections)
        assertFalse(tvLanAi.enableFakeDns)
        assertTrue(tvLanAi.runAiProbe)
        assertEquals(30, tvLanAi.qualityCheckIntervalMinutes)
    }

    @Test
    fun settingsHelpCatalogCoversAllComplexSettingsWithoutDuplicates() {
        val keys = SettingsHelpCatalog.entries.map { it.key }
        assertEquals("Keys must be unique", keys.size, keys.distinct().size)

        val requiredComplexKeys = listOf(
            Key.RU_PROTECTION,
            Key.GLOBAL_EXIT_PROXY_ENABLED,
            Key.APP_MONITOR_ENABLED,
            Key.BYPASS_LAN,
            Key.BYPASS_LAN_IN_CORE,
            Key.TRAFFIC_SNIFFING,
            Key.RESOLVE_DESTINATION,
            Key.IPV6_MODE,
            Key.RULES_PROVIDER,
            Key.REMOTE_DNS,
            Key.DIRECT_DNS,
            Key.ENABLE_DNS_ROUTING,
            Key.ENABLE_FAKEDNS,
            Key.SERVICE_MODE,
            Key.TUN_IMPLEMENTATION,
            Key.MTU,
            Key.APPEND_HTTP_PROXY,
            Key.ALLOW_ACCESS,
            Key.ENABLE_CLASH_API,
            Key.NETWORK_CHANGE_RESET_CONNECTIONS,
            Key.WAKE_RESET_CONNECTIONS,
            Key.GLOBAL_ALLOW_INSECURE,
            Key.LOG_LEVEL,
            Key.ACQUIRE_WAKE_LOCK,
        )
        for (req in requiredComplexKeys) {
            val entry = SettingsHelpCatalog.findByKey(req)
            assertTrue("Missing help entry for $req", entry != null)
            assertNotEquals(0, entry!!.whatRes)
            assertNotEquals(0, entry.whyRes)
            assertNotEquals(0, entry.recommendationRes)
        }
    }
}
