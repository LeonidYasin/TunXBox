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
    const val LEGACY_GOOGLE_DOH_URL = "https://dns.google/dns-query"
    const val DIRECT_IP_GOOGLE_DOH_URL = "https://8.8.8.8/dns-query"

    val STUN_UDP_PORTS = listOf(3478, 5349)
    val STUN_UDP_PORT_RANGES = listOf("19302:19309")

    val THIRD_PARTY_DOH_DOMAINS = listOf(
        "dns.google",
        "dns.google.com",
        "cloudflare-dns.com",
        "chrome.cloudflare-dns.com",
        "1dot1dot1dot1.cloudflare-dns.com",
        "dns64.cloudflare-dns.com",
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
        "yandex.by",
        "yandex.kz",
        "yandexcloud.net",
        "yastatic.net",
        "vk.com",
        "vk.me",
        "userapi.com",
        "vk-cdn.net",
        "cdn-vk.net",
        "vkuser.net",
        "vkuservideo.net",
        "vkuseraudio.net",
        "vkuserlive.net",
        "mvk.com",
        "my.com",
        "mycdn.me",
        "okcdn.ru",
        "ozonusercontent.com",
        "wbstatic.net",
        "wbcontent.net",
        "sberbank.com",
        "avito.st",
        "avito.tech",
        "hh.kz",
        "2gis.com",
    )

    /**
     * Third-party anti-bot / captcha widget domains frequently used by Russian sites (Avito, Ozon, etc.).
     * Intentionally NOT included in global [RU_DOMAIN_SUFFIXES] so foreign apps (Discord, Chrome, Cloudflare)
     * keep consistent VPN egress; instead aligned on demand via scoped per-app direct rules.
     */
    val RU_ANTIBOT_ALIGN_DOMAINS = listOf(
        "geetest.com",
        "hcaptcha.com",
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

    /**
     * When IPv6 is disabled in VPN mode, Android must still route global IPv6 traffic into TUN
     * and let the core block it; otherwise dual-stack cellular/Wi-Fi networks leak and bypass
     * the tunnel directly over native IPv6.
     */
    fun shouldCaptureAndBlockIpv6InTun(
        isVpnMode: Boolean,
        effectiveIpv6Mode: Int,
    ): Boolean = isVpnMode && effectiveIpv6Mode == IPV6_DISABLED

    /**
     * Top-level `dns.strategy` controls queries that fall through `dns.rules` to `dns.final`
     * (such as `dns-remote`). When RU Protection or IPv6 Disable is active, locking `dns.strategy`
     * to `ipv4_only` drops `AAAA` lookups in `dns.Client` instead of returning IPv6 addresses
     * that get blocked by the `tun-in` IPv6 rule.
     */
    fun resolveDefaultDnsStrategy(
        ruProtectionActive: Boolean,
        effectiveIpv6Mode: Int,
        fallbackStrategy: String?,
    ): String? = if (ruProtectionActive || effectiveIpv6Mode == IPV6_DISABLED) {
        "ipv4_only"
    } else {
        fallbackStrategy
    }

    /**
     * Under RU Protection, upgrades legacy domain-based Google DoH (`https://dns.google/dns-query`)
     * to its IP-literal equivalent (`https://8.8.8.8/dns-query`) so remote DNS inside the proxy
     * tunnel never depends on local ISP DNS (`dns-direct`) to resolve `dns.google`.
     */
    fun resolveRemoteDnsServers(
        configuredRemoteDns: List<String>,
        ruProtectionActive: Boolean,
    ): List<String> = configuredRemoteDns.map { raw ->
        val trimmed = raw.trim()
        if (ruProtectionActive && trimmed.equals(LEGACY_GOOGLE_DOH_URL, ignoreCase = true)) {
            DIRECT_IP_GOOGLE_DOH_URL
        } else {
            trimmed
        }
    }

    fun shouldDetourRemoteDnsThroughProxy(
        forTest: Boolean,
        isStandaloneByeDpi: Boolean,
    ): Boolean = !forTest && !isStandaloneByeDpi

    /**
     * Returns true only when [dnsAddress] specifies a remote DNS host by domain name rather
     * than an IP literal or special local/fakeip/rcode/dhcp scheme.
     */
    fun needsAddressResolver(dnsAddress: String): Boolean {
        val trimmed = dnsAddress.trim()
        if (trimmed.isEmpty()) return false
        val lower = trimmed.lowercase()
        if (lower == "local" || lower == "fakeip" ||
            lower.startsWith("rcode://") || lower.startsWith("dhcp://")
        ) {
            return false
        }
        val withoutScheme = if ("://" in trimmed) trimmed.substringAfter("://") else trimmed
        val authority = withoutScheme.substringBefore('/').substringBefore('?').substringBefore('#')
        val hostPort = authority.substringAfter('@')
        val host = when {
            hostPort.startsWith("[") -> hostPort.substringAfter('[').substringBefore(']')
            hostPort.count { it == ':' } == 1 -> hostPort.substringBefore(':')
            else -> hostPort
        }
        if (host.isEmpty()) return false
        return !isIpLiteral(host)
    }

    private fun isIpLiteral(host: String): Boolean {
        if (':' in host) {
            return host.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' || it == ':' || it == '.' }
        }
        val parts = host.split('.')
        if (parts.size != 4) return false
        return parts.all { part ->
            val value = part.toIntOrNull() ?: return false
            value in 0..255 && part == value.toString()
        }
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
        val bypassMode: Boolean = true,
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
                bypassMode = bypassMode,
            )
        }

        if (!bypassMode) {
            val customAllowlist = currentIndividual - currentAutoExcluded
            val invertedCatalogOnly = currentProxyApps &&
                currentIndividual.isNotEmpty() &&
                currentIndividual.all { it in catalogPackages }
            val emptyAutoAllowlist = currentAutoProxyApps && customAllowlist.isEmpty()
            if (!invertedCatalogOnly && !emptyAutoAllowlist) {
                // Genuine user allowlist (`bypass = false`): strip stale RU auto-exclusions if any,
                // keep the user's non-RU allowlist intact.
                val changed = customAllowlist != currentIndividual || currentAutoExcluded.isNotEmpty()
                return SyncResult(
                    proxyApps = currentProxyApps,
                    autoProxyApps = currentAutoProxyApps,
                    individual = customAllowlist,
                    autoExcluded = emptySet(),
                    changed = changed,
                    bypassMode = false,
                )
            }
            // Inverted RU Protection state (only RU catalog apps inside allowlist, excluding YouTube
            // and all global apps): auto-heal back to bypass mode (`bypass = true`).
            val recovered = computeSyncState(
                ruProtectionEnabled = true,
                bypassMode = true,
                currentProxyApps = currentProxyApps,
                currentAutoProxyApps = true,
                currentIndividual = currentIndividual,
                currentAutoExcluded = currentAutoExcluded,
                currentManualInclude = currentManualInclude,
                catalogPackages = catalogPackages,
                installedPackages = installedPackages,
                selfPackageName = selfPackageName,
            )
            return recovered.copy(changed = true, bypassMode = true)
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
            bypassMode = true,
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
