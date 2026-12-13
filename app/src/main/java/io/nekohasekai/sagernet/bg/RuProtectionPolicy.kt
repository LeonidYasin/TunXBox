package io.nekohasekai.sagernet.bg

/**
 * Pure JVM policy for «Защита РФ» (RU Protection & Anti-Leak mode):
 * - In-tunnel direct bypass rules (RU domains, non-.ru RU ecosystem domains, geoip:ru, geosite:category-ru)
 * - Anti-leak & anti-fingerprinting shields (disable FakeDNS, switch Direct DNS to local ISP DNS,
 *   force IPv6 disabled, reject WebRTC/STUN UDP probes, block browser third-party DoH bypass,
 *   omit unused loopback mixed proxy port 2080 when LAN access and HTTP proxy append are off)
 * - Per-app exclusion merge/revert state machine respecting user's manual overrides.
 */
object RuProtectionPolicy {

    const val IPV6_DISABLED = 0
    const val LOCAL_DNS_ADDRESS = "local"

    val STUN_UDP_PORTS = listOf(3478, 5349)
    val STUN_UDP_PORT_RANGES = listOf("19302:19309")

    val THIRD_PARTY_DOH_DOMAINS = listOf(
        "dns.google",
        "dns.google.com",
        "cloudflare-dns.com",
        "one.one.one.one",
        "mozilla.cloudflare-dns.com",
        "security.cloudflare-dns.com",
        "family.cloudflare-dns.com",
        "dns.quad9.net",
        "dns9.quad9.net",
        "dns10.quad9.net",
        "dns11.quad9.net",
        "dns.adguard.com",
        "dns.adguard-dns.com",
        "doh.opendns.com",
        "dns.nextdns.io",
        "dns.alidns.com",
    )

    val THIRD_PARTY_DOH_CIDRS = listOf(
        "8.8.8.8/32",
        "8.8.4.4/32",
        "1.1.1.1/32",
        "1.0.0.1/32",
        "9.9.9.9/32",
        "149.112.112.112/32",
        "94.140.14.14/32",
        "94.140.15.15/32",
        "208.67.222.222/32",
        "208.67.220.220/32",
    )

    val THIRD_PARTY_DOH_PORTS = listOf(443, 853)

    val RU_DOMAIN_SUFFIXES = listOf(
        ".ru",
        ".xn--p1ai",     // .рф
        ".su",
        ".moscow",
        ".tatar",
        ".xn--80adxhks", // .москва
        ".xn--p1acf",    // .рус
        ".yandex",
        ".vk",
        ".sber",
        "yandex.com",
        "yandex.net",
        "yandex.st",
        "yastatic.net",
        "vk.com",
        "vk.me",
        "userapi.com",
        "vk-cdn.net",
        "mvk.com",
        "mycdn.me",
        "okcdn.ru",
        "wbstatic.net",
        "sberbank.com",
        "avito.st",
        "2gis.com",
    )

    val RU_RULE_SET_DOMAINS = listOf("geosite:category-ru")
    val RU_RULE_SET_IPS = listOf("geoip:ru")

    data class EffectiveConfigOptions(
        val ruProtectionActive: Boolean,
        val useFakeDns: Boolean,
        val effectiveIpv6Mode: Int,
        val directDnsServers: List<String>,
        val includeMixedInbound: Boolean,
        val forceSniffing: Boolean,
    )

    fun resolveConfigOptions(
        ruProtectionEnabled: Boolean,
        forTest: Boolean,
        forExport: Boolean,
        isStandaloneByeDpi: Boolean,
        isVpnMode: Boolean,
        allowAccess: Boolean,
        appendHttpProxy: Boolean,
        enableFakeDns: Boolean,
        configuredIpv6Mode: Int,
        configuredDirectDns: List<String>,
    ): EffectiveConfigOptions {
        val active = ruProtectionEnabled && !forTest && !forExport && !isStandaloneByeDpi
        return EffectiveConfigOptions(
            ruProtectionActive = active,
            useFakeDns = enableFakeDns && !forTest && !isStandaloneByeDpi && !active,
            effectiveIpv6Mode = when {
                forTest -> configuredIpv6Mode
                active -> IPV6_DISABLED
                else -> configuredIpv6Mode
            },
            directDnsServers = if (active) listOf(LOCAL_DNS_ADDRESS) else configuredDirectDns,
            includeMixedInbound = !isVpnMode || !active || allowAccess || appendHttpProxy,
            forceSniffing = active,
        )
    }

    fun parsePackageList(raw: String): Set<String> = raw
        .lineSequence()
        .map { it.substringBefore('#').trim() }
        .filter { it.isNotEmpty() }
        .toCollection(LinkedHashSet())

    fun serializePackageList(packages: Iterable<String>): String = packages
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .distinct()
        .sorted()
        .joinToString("\n")

    data class SyncResult(
        val proxyApps: Boolean,
        val autoProxyApps: Boolean,
        val individual: Set<String>,
        val autoExcluded: Set<String>,
        val changed: Boolean,
    )

    /**
     * Computes deterministic exclusion state without erasing custom non-RU user selections
     * or forcing re-exclusion of RU packages the user explicitly kept inside VPN.
     */
    fun computeSyncState(
        ruProtectionEnabled: Boolean,
        bypassMode: Boolean,
        currentProxyApps: Boolean,
        currentAutoProxyApps: Boolean,
        currentIndividual: Set<String>,
        currentAutoExcluded: Set<String>,
        currentManualInclude: Set<String>,
        catalogPackages: Set<String>,
        installedPackages: Set<String>,
        selfPackageName: String? = null,
    ): SyncResult {
        if (!ruProtectionEnabled) {
            val nextIndividual = currentIndividual - currentAutoExcluded
            val nextAutoExcluded = emptySet<String>()
            val nextProxyApps = if (currentAutoProxyApps && nextIndividual.isEmpty()) false else currentProxyApps
            val nextAutoProxyApps = false
            val changed = nextProxyApps != currentProxyApps ||
                nextAutoProxyApps != currentAutoProxyApps ||
                nextIndividual != currentIndividual ||
                nextAutoExcluded != currentAutoExcluded
            return SyncResult(
                proxyApps = nextProxyApps,
                autoProxyApps = nextAutoProxyApps,
                individual = nextIndividual,
                autoExcluded = nextAutoExcluded,
                changed = changed,
            )
        }

        if (!bypassMode) {
            // In allowlist mode (bypass = false), unlisted apps already bypass VPN at OS level.
            return SyncResult(
                proxyApps = currentProxyApps,
                autoProxyApps = currentAutoProxyApps,
                individual = currentIndividual,
                autoExcluded = currentAutoExcluded,
                changed = false,
            )
        }

        val eligibleRuApps = catalogPackages
            .asSequence()
            .filter { it in installedPackages && it != selfPackageName }
            .filter { it !in currentManualInclude }
            .toCollection(LinkedHashSet())

        val staleAuto = currentAutoExcluded - eligibleRuApps
        val nextIndividual = (currentIndividual - staleAuto) + eligibleRuApps
        val nextProxyApps = if (nextIndividual.isNotEmpty()) true else currentProxyApps
        val nextAutoProxyApps = currentAutoProxyApps || (!currentProxyApps && nextProxyApps)
        val changed = nextProxyApps != currentProxyApps ||
            nextAutoProxyApps != currentAutoProxyApps ||
            nextIndividual != currentIndividual ||
            eligibleRuApps != currentAutoExcluded

        return SyncResult(
            proxyApps = nextProxyApps,
            autoProxyApps = nextAutoProxyApps,
            individual = nextIndividual,
            autoExcluded = eligibleRuApps,
            changed = changed,
        )
    }

    data class ManualToggleResult(
        val manualInclude: Set<String>,
        val autoExcluded: Set<String>,
    )

    fun recordManualToggle(
        packageName: String,
        isExcludedInBypassMode: Boolean,
        bypassMode: Boolean,
        catalogPackages: Set<String>,
        currentManualInclude: Set<String>,
        currentAutoExcluded: Set<String>,
    ): ManualToggleResult {
        if (!bypassMode || packageName !in catalogPackages) {
            return ManualToggleResult(currentManualInclude, currentAutoExcluded)
        }
        return if (isExcludedInBypassMode) {
            ManualToggleResult(
                manualInclude = currentManualInclude - packageName,
                autoExcluded = currentAutoExcluded + packageName,
            )
        } else {
            ManualToggleResult(
                manualInclude = currentManualInclude + packageName,
                autoExcluded = currentAutoExcluded - packageName,
            )
        }
    }

    /**
     * Evaluates whether [packageName] bypasses the Android VPN interface at runtime,
     * handling allowlist (`bypassMode = false`), blocklist (`bypassMode = true`),
     * and dynamic RU Protection (`!proxyApps && ruProtectionEnabled`).
     */
    fun isAppExcludedFromVpn(
        packageName: String,
        proxyApps: Boolean,
        bypassMode: Boolean,
        individual: Set<String>,
        ruProtectionEnabled: Boolean,
        activeRuExclusions: Set<String> = emptySet(),
    ): Boolean = when {
        !proxyApps -> ruProtectionEnabled && packageName in activeRuExclusions
        bypassMode -> packageName in individual || (ruProtectionEnabled && packageName in activeRuExclusions)
        else -> packageName !in individual
    }
}
