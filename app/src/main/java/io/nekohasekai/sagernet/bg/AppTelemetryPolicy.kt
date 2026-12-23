package io.nekohasekai.sagernet.bg

import io.nekohasekai.sagernet.fmt.TAG_BYPASS
import io.nekohasekai.sagernet.fmt.TAG_BLOCK

/**
 * Pure JVM classifier and auto-promotion policy for live per-app network telemetry.
 * Works purely from real sing-box tracked connection snapshots (never fabricates entries).
 */
object AppTelemetryPolicy {

    enum class ProbeCategory {
        STUN_IP_PROBE,
        DOH_BYPASS,
        MULTICAST_LAN_SCAN,
        IP_CHECKER,
        RU_TELEMETRY_ANTIFRAUD,
        RU_DIRECT_HOST,
        TUNNEL_GENERAL,
    }

    enum class ActionTaken {
        BLOCKED,
        DIRECT_RU,
        TUNNELED,
    }

    data class RawConnSample(
        val id: Long,
        val network: String,
        val outbound: String,
        val rule: String,
        val destHost: String,
        val destPort: Int,
        val protocol: String,
        val process: String,
        val uploadBytes: Long,
        val downloadBytes: Long,
        val startedMs: Long,
    )

    data class ClassifiedEvent(
        val id: Long,
        val timestampMs: Long,
        val packageName: String,
        val network: String,
        val protocol: String,
        val destHost: String,
        val destPort: Int,
        val outbound: String,
        val category: ProbeCategory,
        val actionTaken: ActionTaken,
    )

    data class AppCounts(
        val packageName: String,
        val totalEvents: Int,
        val ruOrProbeEvents: Int,
        val blockedEvents: Int,
    )

    /**
     * Browsers, WebViews, core system uploaders, and global messengers that handle mixed
     * domestic & foreign traffic — never auto-excluded at OS level so foreign sites keep VPN.
     */
    val PROTECTED_GLOBAL_PACKAGES = setOf(
        "android",
        "com.android.providers.downloads",
        "com.android.chrome",
        "com.chrome.beta",
        "com.chrome.dev",
        "com.chrome.canary",
        "org.mozilla.firefox",
        "org.mozilla.fenix",
        "org.mozilla.focus",
        "com.opera.browser",
        "com.opera.mini.native",
        "com.microsoft.emmx",
        "com.brave.browser",
        "com.vivaldi.browser",
        "com.duckduckgo.mobile.android",
        "com.sec.android.app.sbrowser",
        "org.chromium.webview_shell",
        "com.google.android.webview",
        "com.android.webview",
        "org.telegram.messenger",
        "org.telegram.messenger.web",
        "org.thunderdog.challegram",
        "com.whatsapp",
        "com.viber.voip",
        "com.discord",
        "com.google.android.youtube",
        "com.google.android.youtube.tv",
        "com.google.android.apps.youtube.music",
        "com.google.android.apps.youtube.creator",
        "com.netflix.mediaclient",
    )

    val IP_CHECKER_HOSTS = setOf(
        "2ip.ru",
        "2ip.io",
        "ipinfo.io",
        "api.ipify.org",
        "ipify.org",
        "ifconfig.me",
        "ifconfig.co",
        "icanhazip.com",
        "ident.me",
        "checkip.amazonaws.com",
        "ip-api.com",
        "myip.com",
        "whoer.net",
        "browserleaks.com",
        "ipleak.net",
        "dnsleaktest.com",
        "ipwho.is",
        "ipapi.co",
        "eth0.me",
    )

    val RU_TELEMETRY_ANTIFRAUD_SUFFIXES = listOf(
        "appmetrica.yandex.net",
        "appmetrica.yandex.ru",
        "mc.yandex.ru",
        "mc.yandex.com",
        "metrica.yandex.ru",
        "an.yandex.ru",
        "stat.yandex.ru",
        "tracker-api.vk.com",
        "af.vk.com",
        "top-fwz1.mail.ru",
        "ad.mail.ru",
        "mytracker.mail.ru",
        "api.tracker.my.com",
        "sdk.my.com",
        "tns-counter.ru",
        "click.mail.ru",
        "telemetry.ozon.ru",
        "stat.sberbank.ru",
    )

    private val STUN_PORTS = setOf(3478, 5349)

    private val DOH_DOMAINS_SET = RuProtectionPolicy.THIRD_PARTY_DOH_DOMAINS.toSet()
    private val DOH_IPS_SET = RuProtectionPolicy.THIRD_PARTY_DOH_CIDRS
        .map { it.substringBefore('/') }
        .toSet()

    fun isProtectedGlobalPackage(packageName: String, selfPackageName: String? = null): Boolean {
        if (packageName.isBlank()) return true
        if (packageName == selfPackageName) return true
        if (packageName.startsWith("uid:")) return true
        return packageName in PROTECTED_GLOBAL_PACKAGES
    }

    fun normalizePackageName(rawProcess: String): String {
        val trimmed = rawProcess.trim()
        return if (trimmed.isEmpty()) "unknown" else trimmed
    }

    fun matchesDomainOrSubdomain(host: String, domain: String): Boolean {
        val h = host.lowercase()
        val d = domain.lowercase()
        return h == d || h.endsWith(".$d")
    }

    fun isPrivateOrMulticastAddress(host: String): Boolean {
        val h = host.trim().lowercase()
        if (h.startsWith("10.") || h.startsWith("192.168.") || h.startsWith("127.")) return true
        if (h.startsWith("169.254.") || h.startsWith("fe80:") || h.startsWith("ff")) return true
        if (h.startsWith("172.")) {
            val second = h.removePrefix("172.").substringBefore('.').toIntOrNull()
            if (second != null && second in 16..31) return true
        }
        val firstOctet = h.substringBefore('.').toIntOrNull()
        return firstOctet != null && firstOctet in 224..255
    }

    fun isRuEcosystemHost(host: String): Boolean {
        val h = host.trim().lowercase()
        if (h.isEmpty()) return false
        return RuProtectionPolicy.RU_DOMAIN_SUFFIXES.any { suffix ->
            val clean = suffix.trimStart('.')
            h == clean || h.endsWith(".$clean")
        }
    }

    fun classify(sample: RawConnSample): ClassifiedEvent {
        val host = sample.destHost.trim().lowercase()
        val proto = sample.protocol.trim().lowercase()
        val net = sample.network.trim().lowercase()
        val port = sample.destPort
        val pkg = normalizePackageName(sample.process)

        val action = when {
            sample.outbound == TAG_BLOCK -> ActionTaken.BLOCKED
            sample.outbound == TAG_BYPASS -> ActionTaken.DIRECT_RU
            else -> ActionTaken.TUNNELED
        }

        val category = when {
            proto == "stun" || (net == "udp" && (port in STUN_PORTS || port in 19302..19309)) ->
                ProbeCategory.STUN_IP_PROBE

            port in RuProtectionPolicy.THIRD_PARTY_DOH_PORTS &&
                (host in DOH_IPS_SET || DOH_DOMAINS_SET.any { matchesDomainOrSubdomain(host, it) }) ->
                ProbeCategory.DOH_BYPASS

            port in setOf(5353, 1900) || isPrivateOrMulticastAddress(host) ->
                ProbeCategory.MULTICAST_LAN_SCAN

            IP_CHECKER_HOSTS.any { matchesDomainOrSubdomain(host, it) } ->
                ProbeCategory.IP_CHECKER

            RU_TELEMETRY_ANTIFRAUD_SUFFIXES.any { matchesDomainOrSubdomain(host, it) } ->
                ProbeCategory.RU_TELEMETRY_ANTIFRAUD

            action == ActionTaken.DIRECT_RU || isRuEcosystemHost(host) ||
                sample.rule.contains("geoip:ru") ||
                sample.rule.contains("geosite:category-ru") ||
                sample.rule.contains("geosite:ru") ->
                ProbeCategory.RU_DIRECT_HOST

            else -> ProbeCategory.TUNNEL_GENERAL
        }

        return ClassifiedEvent(
            id = sample.id,
            timestampMs = sample.startedMs,
            packageName = pkg,
            network = net,
            protocol = proto.ifEmpty { net },
            destHost = sample.destHost,
            destPort = port,
            outbound = sample.outbound,
            category = category,
            actionTaken = action,
        )
    }

    fun isRuOrMonitorSignal(category: ProbeCategory): Boolean = category != ProbeCategory.TUNNEL_GENERAL

    fun shouldSuggestOrPromoteRuExclusion(
        counts: AppCounts,
        staticCatalog: Set<String>,
        manualInclude: Set<String>,
        alreadyPromoted: Set<String>,
        selfPackageName: String? = null,
    ): Boolean {
        val pkg = counts.packageName
        if (isProtectedGlobalPackage(pkg, selfPackageName)) return false
        if (pkg == "unknown") return false
        if (pkg in staticCatalog || pkg in manualInclude || pkg in alreadyPromoted) return false
        if (counts.totalEvents <= 0 || counts.ruOrProbeEvents <= 0) return false

        val ratioPct = (counts.ruOrProbeEvents * 100) / counts.totalEvents
        if (pkg.startsWith("ru.") && counts.ruOrProbeEvents >= 2 && ratioPct >= 50) {
            return true
        }
        return counts.ruOrProbeEvents >= 3 && ratioPct >= 60
    }
}
