package io.nekohasekai.sagernet.ui

import io.nekohasekai.sagernet.IPv6Mode
import io.nekohasekai.sagernet.Key
import io.nekohasekai.sagernet.TunImplementation
import io.nekohasekai.sagernet.bg.RuProtectionPolicy

/**
 * Curated configuration presets designed for real-world usage scenarios (defaulting to
 * the safest/fastest Russia configuration out of the box). Pure JVM for fast unit testing.
 */
enum class SetupPresetId(val stableKey: String) {
    RU_OPTIMAL("ru_optimal"),
    TV_STREAMING("tv_streaming"),
    AI_COMPAT("ai_compat"),
    STATIC_EXIT_VPS("static_exit_vps"),
    FULL_TUNNEL("full_tunnel"),
}

enum class WizardFailoverChoice {
    KEEP_CURRENT,
    BEST_FAST,
    ALL_WORKING,
    AI_VERIFIED,
}

data class WizardAnswers(
    val inRussiaDirectRu: Boolean = true,
    val tvDevice: Boolean = false,
    val shareOverLan: Boolean = false,
    val useStaticExitVps: Boolean = false,
    val failoverChoice: WizardFailoverChoice = WizardFailoverChoice.BEST_FAST,
)

data class SetupPlan(
    val sourceLabel: String,
    val serviceMode: String = Key.MODE_VPN,
    val ruProtection: Boolean = true,
    val appMonitorEnabled: Boolean = true,
    val appMonitorAutoExcludeRu: Boolean = true,
    val bypassLan: Boolean = true,
    val bypassLanInCore: Boolean = false,
    val allowAccess: Boolean = false,
    val appendHttpProxy: Boolean = false,
    val directDns: String = RuProtectionPolicy.LOCAL_DNS_ADDRESS,
    val remoteDns: String = "https://dns.google/dns-query",
    val enableDnsRouting: Boolean = true,
    val enableFakeDns: Boolean = true,
    val ipv6Mode: Int = IPv6Mode.DISABLE,
    val trafficSniffing: Int = 1,
    val resolveDestination: Boolean = false,
    val tunImplementation: Int = TunImplementation.GVISOR,
    val mtu: Int = 9000,
    val networkChangeResetConnections: Boolean = true,
    val wakeResetConnections: Boolean = false,
    val qualityCheckIntervalMinutes: Int = 60,
    val measureQualitySpeed: Boolean = true,
    val failoverChoice: WizardFailoverChoice = WizardFailoverChoice.KEEP_CURRENT,
    val enableExitVps: Boolean = false,
    val runAiProbe: Boolean = false,
)

object ConfigPresetPolicy {

    const val DEFAULT_REMOTE_DNS = "https://dns.google/dns-query"
    const val DEFAULT_DIRECT_DNS = RuProtectionPolicy.LOCAL_DNS_ADDRESS

    fun presetPlan(preset: SetupPresetId): SetupPlan = when (preset) {
        SetupPresetId.RU_OPTIMAL -> SetupPlan(
            sourceLabel = preset.stableKey,
            ruProtection = true,
            appMonitorEnabled = true,
            appMonitorAutoExcludeRu = true,
            bypassLan = true,
            bypassLanInCore = false,
            allowAccess = false,
            directDns = DEFAULT_DIRECT_DNS,
            remoteDns = DEFAULT_REMOTE_DNS,
            enableDnsRouting = true,
            enableFakeDns = true,
            ipv6Mode = IPv6Mode.DISABLE,
            trafficSniffing = 1,
            tunImplementation = TunImplementation.GVISOR,
            networkChangeResetConnections = true,
            wakeResetConnections = false,
            qualityCheckIntervalMinutes = 60,
            measureQualitySpeed = true,
            failoverChoice = WizardFailoverChoice.BEST_FAST,
        )

        SetupPresetId.TV_STREAMING -> SetupPlan(
            sourceLabel = preset.stableKey,
            ruProtection = true,
            appMonitorEnabled = true,
            appMonitorAutoExcludeRu = true,
            bypassLan = true,
            bypassLanInCore = false,
            allowAccess = false,
            directDns = DEFAULT_DIRECT_DNS,
            remoteDns = DEFAULT_REMOTE_DNS,
            enableDnsRouting = true,
            enableFakeDns = true,
            ipv6Mode = IPv6Mode.DISABLE,
            trafficSniffing = 1,
            tunImplementation = TunImplementation.GVISOR,
            networkChangeResetConnections = true,
            wakeResetConnections = true,
            qualityCheckIntervalMinutes = 30,
            measureQualitySpeed = true,
            failoverChoice = WizardFailoverChoice.BEST_FAST,
        )

        SetupPresetId.AI_COMPAT -> SetupPlan(
            sourceLabel = preset.stableKey,
            ruProtection = true,
            appMonitorEnabled = true,
            appMonitorAutoExcludeRu = true,
            bypassLan = true,
            bypassLanInCore = false,
            allowAccess = false,
            directDns = DEFAULT_DIRECT_DNS,
            remoteDns = DEFAULT_REMOTE_DNS,
            enableDnsRouting = true,
            enableFakeDns = false,
            ipv6Mode = IPv6Mode.DISABLE,
            trafficSniffing = 1,
            resolveDestination = false,
            tunImplementation = TunImplementation.GVISOR,
            networkChangeResetConnections = true,
            wakeResetConnections = false,
            qualityCheckIntervalMinutes = 60,
            measureQualitySpeed = true,
            failoverChoice = WizardFailoverChoice.AI_VERIFIED,
            runAiProbe = true,
        )

        SetupPresetId.STATIC_EXIT_VPS -> presetPlan(SetupPresetId.RU_OPTIMAL).copy(
            sourceLabel = preset.stableKey,
            enableExitVps = true,
        )

        SetupPresetId.FULL_TUNNEL -> SetupPlan(
            sourceLabel = preset.stableKey,
            ruProtection = false,
            appMonitorEnabled = false,
            appMonitorAutoExcludeRu = false,
            bypassLan = true,
            bypassLanInCore = false,
            allowAccess = false,
            directDns = DEFAULT_REMOTE_DNS,
            remoteDns = DEFAULT_REMOTE_DNS,
            enableDnsRouting = true,
            enableFakeDns = true,
            ipv6Mode = IPv6Mode.DISABLE,
            trafficSniffing = 1,
            tunImplementation = TunImplementation.GVISOR,
            networkChangeResetConnections = true,
            wakeResetConnections = false,
            qualityCheckIntervalMinutes = 60,
            measureQualitySpeed = true,
            failoverChoice = WizardFailoverChoice.BEST_FAST,
        )
    }

    fun buildGuidedPlan(answers: WizardAnswers): SetupPlan {
        val ruDirect = answers.inRussiaDirectRu
        return SetupPlan(
            sourceLabel = "guided",
            ruProtection = ruDirect,
            appMonitorEnabled = ruDirect,
            appMonitorAutoExcludeRu = ruDirect,
            bypassLan = true,
            bypassLanInCore = false,
            allowAccess = answers.shareOverLan,
            appendHttpProxy = false,
            directDns = if (ruDirect) DEFAULT_DIRECT_DNS else DEFAULT_REMOTE_DNS,
            remoteDns = DEFAULT_REMOTE_DNS,
            enableDnsRouting = true,
            enableFakeDns = answers.failoverChoice != WizardFailoverChoice.AI_VERIFIED,
            ipv6Mode = IPv6Mode.DISABLE,
            trafficSniffing = 1,
            tunImplementation = TunImplementation.GVISOR,
            networkChangeResetConnections = true,
            wakeResetConnections = answers.tvDevice,
            qualityCheckIntervalMinutes = if (answers.tvDevice) 30 else 60,
            measureQualitySpeed = true,
            failoverChoice = answers.failoverChoice,
            enableExitVps = answers.useStaticExitVps,
            runAiProbe = answers.failoverChoice == WizardFailoverChoice.AI_VERIFIED,
        )
    }
}
