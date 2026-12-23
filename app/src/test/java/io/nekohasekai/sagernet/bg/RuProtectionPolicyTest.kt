package io.nekohasekai.sagernet.bg

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RuProtectionPolicyTest {

    @Test
    fun `resolveConfigOptions enforces local dns, disables FakeDNS and IPv6, and hides unused mixed port`() {
        val opts = RuProtectionPolicy.resolveConfigOptions(
            ruProtectionEnabled = true,
            forTest = false,
            forExport = false,
            isStandaloneByeDpi = false,
            isVpnMode = true,
            allowAccess = false,
            appendHttpProxy = false,
            enableFakeDns = true,
            configuredIpv6Mode = 2,
            configuredDirectDns = listOf("https://223.5.5.5/dns-query"),
        )
        assertTrue(opts.ruProtectionActive)
        assertFalse(opts.useFakeDns)
        assertEquals(RuProtectionPolicy.IPV6_DISABLED, opts.effectiveIpv6Mode)
        assertEquals(listOf(RuProtectionPolicy.LOCAL_DNS_ADDRESS), opts.directDnsServers)
        assertFalse(opts.includeMixedInbound)
        assertTrue(opts.forceSniffing)
        assertEquals(listOf("geosite:category-ru"), RuProtectionPolicy.RU_RULE_SET_DOMAINS)
        assertEquals(listOf("geoip:ru"), RuProtectionPolicy.RU_RULE_SET_IPS)
    }

    @Test
    fun `resolveConfigOptions keeps mixed inbound when LAN access or HTTP proxy append is enabled or in proxy mode`() {
        val lanOn = RuProtectionPolicy.resolveConfigOptions(
            ruProtectionEnabled = true,
            forTest = false,
            forExport = false,
            isStandaloneByeDpi = false,
            isVpnMode = true,
            allowAccess = true,
            appendHttpProxy = false,
            enableFakeDns = true,
            configuredIpv6Mode = 0,
            configuredDirectDns = listOf("1.1.1.1"),
        )
        assertTrue(lanOn.includeMixedInbound)

        val httpOn = RuProtectionPolicy.resolveConfigOptions(
            ruProtectionEnabled = true,
            forTest = false,
            forExport = false,
            isStandaloneByeDpi = false,
            isVpnMode = true,
            allowAccess = false,
            appendHttpProxy = true,
            enableFakeDns = true,
            configuredIpv6Mode = 0,
            configuredDirectDns = listOf("1.1.1.1"),
        )
        assertTrue(httpOn.includeMixedInbound)

        val proxyMode = RuProtectionPolicy.resolveConfigOptions(
            ruProtectionEnabled = true,
            forTest = false,
            forExport = false,
            isStandaloneByeDpi = false,
            isVpnMode = false,
            allowAccess = false,
            appendHttpProxy = false,
            enableFakeDns = true,
            configuredIpv6Mode = 0,
            configuredDirectDns = listOf("1.1.1.1"),
        )
        assertTrue(proxyMode.includeMixedInbound)
    }

    @Test
    fun `resolveConfigOptions restores user settings when disabled`() {
        val disabled = RuProtectionPolicy.resolveConfigOptions(
            ruProtectionEnabled = false,
            forTest = false,
            forExport = false,
            isStandaloneByeDpi = false,
            isVpnMode = true,
            allowAccess = false,
            appendHttpProxy = false,
            enableFakeDns = true,
            configuredIpv6Mode = 2,
            configuredDirectDns = listOf("https://77.88.8.8/dns-query"),
        )
        assertFalse(disabled.ruProtectionActive)
        assertTrue(disabled.useFakeDns)
        assertEquals(2, disabled.effectiveIpv6Mode)
        assertEquals(listOf("https://77.88.8.8/dns-query"), disabled.directDnsServers)
        assertTrue(disabled.includeMixedInbound)
        assertFalse(disabled.forceSniffing)
    }

    @Test
    fun `parsePackageList strips comments and blanks and computeSyncState preserves manual choices`() {
        val catalog = RuProtectionPolicy.parsePackageList(
            """
            # Banks
            ru.sberbankmobile # comment
              com.idamob.tinkoff.android
            ru.rostel

            com.vkontakte.android
            """.trimIndent(),
        )
        assertEquals(
            setOf("ru.sberbankmobile", "com.idamob.tinkoff.android", "ru.rostel", "com.vkontakte.android"),
            catalog,
        )

        // Initial enable: excludes installed RU apps while preserving custom app com.spotify.music
        // and keeping com.vkontakte.android inside VPN as manually requested.
        val first = RuProtectionPolicy.computeSyncState(
            ruProtectionEnabled = true,
            bypassMode = true,
            currentProxyApps = false,
            currentAutoProxyApps = false,
            currentIndividual = setOf("com.spotify.music"),
            currentAutoExcluded = emptySet(),
            currentManualInclude = setOf("com.vkontakte.android"),
            catalogPackages = catalog,
            installedPackages = setOf("com.spotify.music", "ru.sberbankmobile", "com.vkontakte.android"),
            selfPackageName = "com.tunxbox.app",
        )
        assertTrue(first.changed)
        assertTrue(first.proxyApps)
        assertTrue(first.autoProxyApps)
        assertEquals(setOf("com.spotify.music", "ru.sberbankmobile"), first.individual)
        assertEquals(setOf("ru.sberbankmobile"), first.autoExcluded)

        // Newly installed RU app is picked up automatically
        val afterInstall = RuProtectionPolicy.computeSyncState(
            ruProtectionEnabled = true,
            bypassMode = true,
            currentProxyApps = first.proxyApps,
            currentAutoProxyApps = first.autoProxyApps,
            currentIndividual = first.individual,
            currentAutoExcluded = first.autoExcluded,
            currentManualInclude = setOf("com.vkontakte.android"),
            catalogPackages = catalog,
            installedPackages = setOf("com.spotify.music", "ru.sberbankmobile", "com.vkontakte.android", "ru.rostel"),
            selfPackageName = "com.tunxbox.app",
        )
        assertTrue(afterInstall.changed)
        assertEquals(setOf("com.spotify.music", "ru.sberbankmobile", "ru.rostel"), afterInstall.individual)
        assertEquals(setOf("ru.sberbankmobile", "ru.rostel"), afterInstall.autoExcluded)

        // Turning RU Protection off removes only auto-excluded packages, leaving custom manual selection intact
        val afterDisable = RuProtectionPolicy.computeSyncState(
            ruProtectionEnabled = false,
            bypassMode = true,
            currentProxyApps = afterInstall.proxyApps,
            currentAutoProxyApps = afterInstall.autoProxyApps,
            currentIndividual = afterInstall.individual,
            currentAutoExcluded = afterInstall.autoExcluded,
            currentManualInclude = setOf("com.vkontakte.android"),
            catalogPackages = catalog,
            installedPackages = setOf("com.spotify.music", "ru.sberbankmobile", "com.vkontakte.android", "ru.rostel"),
            selfPackageName = "com.tunxbox.app",
        )
        assertTrue(afterDisable.changed)
        assertEquals(setOf("com.spotify.music"), afterDisable.individual)
        assertTrue(afterDisable.autoExcluded.isEmpty())
        assertTrue(afterDisable.proxyApps)
        assertFalse(afterDisable.autoProxyApps)
    }

    @Test
    fun `computeSyncState reverts auto-enabled proxyApps when no manual exclusions remain`() {
        val catalog = setOf("ru.sberbankmobile")
        val enabled = RuProtectionPolicy.computeSyncState(
            ruProtectionEnabled = true,
            bypassMode = true,
            currentProxyApps = false,
            currentAutoProxyApps = false,
            currentIndividual = emptySet(),
            currentAutoExcluded = emptySet(),
            currentManualInclude = emptySet(),
            catalogPackages = catalog,
            installedPackages = setOf("ru.sberbankmobile"),
        )
        assertTrue(enabled.proxyApps)
        assertTrue(enabled.autoProxyApps)

        val disabled = RuProtectionPolicy.computeSyncState(
            ruProtectionEnabled = false,
            bypassMode = true,
            currentProxyApps = enabled.proxyApps,
            currentAutoProxyApps = enabled.autoProxyApps,
            currentIndividual = enabled.individual,
            currentAutoExcluded = enabled.autoExcluded,
            currentManualInclude = emptySet(),
            catalogPackages = catalog,
            installedPackages = setOf("ru.sberbankmobile"),
        )
        assertFalse(disabled.proxyApps)
        assertFalse(disabled.autoProxyApps)
        assertTrue(disabled.individual.isEmpty())
    }

    @Test
    fun `recordManualToggle updates manualInclude cleanly in bypass mode`() {
        val catalog = setOf("com.vkontakte.android", "ru.sberbankmobile")
        val uncheckVk = RuProtectionPolicy.recordManualToggle(
            packageName = "com.vkontakte.android",
            isExcludedInBypassMode = false,
            bypassMode = true,
            catalogPackages = catalog,
            currentManualInclude = emptySet(),
            currentAutoExcluded = setOf("com.vkontakte.android", "ru.sberbankmobile"),
        )
        assertEquals(setOf("com.vkontakte.android"), uncheckVk.manualInclude)
        assertEquals(setOf("ru.sberbankmobile"), uncheckVk.autoExcluded)

        val recheckVk = RuProtectionPolicy.recordManualToggle(
            packageName = "com.vkontakte.android",
            isExcludedInBypassMode = true,
            bypassMode = true,
            catalogPackages = catalog,
            currentManualInclude = uncheckVk.manualInclude,
            currentAutoExcluded = uncheckVk.autoExcluded,
        )
        assertTrue(recheckVk.manualInclude.isEmpty())
        assertEquals(setOf("ru.sberbankmobile", "com.vkontakte.android"), recheckVk.autoExcluded)
    }

    @Test
    fun `isAppExcludedFromVpn handles allowlist, bypass, and all-apps modes accurately`() {
        val allowlist = setOf("com.agy", "org.telegram.messenger")
        assertTrue(
            RuProtectionPolicy.isAppExcludedFromVpn(
                packageName = "ru.sberbankmobile",
                proxyApps = true,
                bypassMode = false,
                individual = allowlist,
                ruProtectionEnabled = true,
            ),
        )
        assertFalse(
            RuProtectionPolicy.isAppExcludedFromVpn(
                packageName = "org.telegram.messenger",
                proxyApps = true,
                bypassMode = false,
                individual = allowlist,
                ruProtectionEnabled = true,
            ),
        )
        assertTrue(
            RuProtectionPolicy.isAppExcludedFromVpn(
                packageName = "ru.sberbankmobile",
                proxyApps = false,
                bypassMode = false,
                individual = allowlist,
                ruProtectionEnabled = true,
                activeRuExclusions = setOf("ru.sberbankmobile"),
            ),
        )
        assertTrue(
            RuProtectionPolicy.isAppExcludedFromVpn(
                packageName = "ru.ozon.app.android",
                proxyApps = true,
                bypassMode = true,
                individual = setOf("ru.ozon.app.android"),
                ruProtectionEnabled = true,
            ),
        )
    }

    @Test
    fun `disabled IPv6 in VPN mode still captures IPv6 in TUN to prevent carrier bypass`() {
        assertTrue(RuProtectionPolicy.shouldCaptureAndBlockIpv6InTun(isVpnMode = true, effectiveIpv6Mode = RuProtectionPolicy.IPV6_DISABLED))
        assertFalse(RuProtectionPolicy.shouldCaptureAndBlockIpv6InTun(isVpnMode = false, effectiveIpv6Mode = RuProtectionPolicy.IPV6_DISABLED))
        assertFalse(RuProtectionPolicy.shouldCaptureAndBlockIpv6InTun(isVpnMode = true, effectiveIpv6Mode = 2))
    }

    @Test
    fun `computeSyncState auto-heals inverted RU-only allowlist back to bypass while keeping custom allowlists`() {
        val catalog = setOf("com.yandex.browser", "ru.yandex.mail")
        val installed = setOf("com.yandex.browser", "ru.yandex.mail", "com.google.android.youtube")

        val healed = RuProtectionPolicy.computeSyncState(
            ruProtectionEnabled = true,
            bypassMode = false,
            currentProxyApps = true,
            currentAutoProxyApps = false,
            currentIndividual = setOf("com.yandex.browser", "ru.yandex.mail"),
            currentAutoExcluded = emptySet(),
            currentManualInclude = emptySet(),
            catalogPackages = catalog,
            installedPackages = installed,
        )
        assertTrue(healed.changed)
        assertTrue(healed.bypassMode)
        assertTrue(healed.proxyApps)
        assertEquals(catalog, healed.individual)
        assertFalse(
            RuProtectionPolicy.isAppExcludedFromVpn(
                packageName = "com.google.android.youtube",
                proxyApps = healed.proxyApps,
                bypassMode = healed.bypassMode,
                individual = healed.individual,
                ruProtectionEnabled = true,
                activeRuExclusions = healed.autoExcluded,
            ),
        )

        val custom = RuProtectionPolicy.computeSyncState(
            ruProtectionEnabled = true,
            bypassMode = false,
            currentProxyApps = true,
            currentAutoProxyApps = false,
            currentIndividual = setOf("com.google.android.youtube", "com.yandex.browser"),
            currentAutoExcluded = setOf("com.yandex.browser"),
            currentManualInclude = emptySet(),
            catalogPackages = catalog,
            installedPackages = installed,
        )
        assertFalse(custom.bypassMode)
        assertEquals(setOf("com.google.android.youtube"), custom.individual)
        assertTrue(custom.autoExcluded.isEmpty())
    }

    @Test
    fun `resolveRemoteDnsServers upgrades legacy google doh under RU protection and skips address_resolver for IP literals`() {
        assertEquals(
            listOf(RuProtectionPolicy.DIRECT_IP_GOOGLE_DOH_URL),
            RuProtectionPolicy.resolveRemoteDnsServers(
                listOf(RuProtectionPolicy.LEGACY_GOOGLE_DOH_URL),
                ruProtectionActive = true,
            ),
        )
        assertEquals(
            listOf("https://1.1.1.1/dns-query"),
            RuProtectionPolicy.resolveRemoteDnsServers(
                listOf("https://1.1.1.1/dns-query"),
                ruProtectionActive = true,
            ),
        )
        assertEquals(
            listOf(RuProtectionPolicy.LEGACY_GOOGLE_DOH_URL),
            RuProtectionPolicy.resolveRemoteDnsServers(
                listOf(RuProtectionPolicy.LEGACY_GOOGLE_DOH_URL),
                ruProtectionActive = false,
            ),
        )

        assertFalse(RuProtectionPolicy.needsAddressResolver("https://8.8.8.8/dns-query"))
        assertFalse(RuProtectionPolicy.needsAddressResolver("tls://1.1.1.1:853"))
        assertFalse(RuProtectionPolicy.needsAddressResolver("https://[2606:4700:4700::1111]/dns-query"))
        assertFalse(RuProtectionPolicy.needsAddressResolver("local"))
        assertTrue(RuProtectionPolicy.needsAddressResolver("https://dns.google/dns-query"))
        assertTrue(RuProtectionPolicy.needsAddressResolver("https://dns.quad9.net/dns-query"))

        assertTrue(RuProtectionPolicy.shouldDetourRemoteDnsThroughProxy(forTest = false, isStandaloneByeDpi = false))
        assertFalse(RuProtectionPolicy.shouldDetourRemoteDnsThroughProxy(forTest = true, isStandaloneByeDpi = false))
        assertFalse(RuProtectionPolicy.shouldDetourRemoteDnsThroughProxy(forTest = false, isStandaloneByeDpi = true))

        assertEquals(
            "ipv4_only",
            RuProtectionPolicy.resolveDefaultDnsStrategy(
                ruProtectionActive = true,
                effectiveIpv6Mode = RuProtectionPolicy.IPV6_DISABLED,
                fallbackStrategy = "prefer_ipv4",
            ),
        )
        assertEquals(
            "ipv4_only",
            RuProtectionPolicy.resolveDefaultDnsStrategy(
                ruProtectionActive = false,
                effectiveIpv6Mode = RuProtectionPolicy.IPV6_DISABLED,
                fallbackStrategy = "prefer_ipv4",
            ),
        )
        assertEquals(
            "prefer_ipv4",
            RuProtectionPolicy.resolveDefaultDnsStrategy(
                ruProtectionActive = false,
                effectiveIpv6Mode = 1,
                fallbackStrategy = "prefer_ipv4",
            ),
        )
    }

    @Test
    fun `RU_DOMAIN_SUFFIXES covers Russian CDN and SmartCaptcha without leaking global anti-bot widgets`() {
        val expectedSafeRu = listOf(
            "yandexcloud.net",
            "yandex.by",
            "yandex.kz",
            "ozonusercontent.com",
            "wbcontent.net",
            "avito.st",
            "avito.tech",
            "cdn-vk.net",
            "vkuser.net",
            "hh.kz",
            "my.com",
        )
        expectedSafeRu.forEach { domain ->
            assertTrue("Missing $domain in RU_DOMAIN_SUFFIXES", domain in RuProtectionPolicy.RU_DOMAIN_SUFFIXES)
        }
        assertFalse("geetest.com must stay opt-in scoped", "geetest.com" in RuProtectionPolicy.RU_DOMAIN_SUFFIXES)
        assertFalse("hcaptcha.com must stay opt-in scoped", "hcaptcha.com" in RuProtectionPolicy.RU_DOMAIN_SUFFIXES)
        assertTrue("geetest.com" in RuProtectionPolicy.RU_ANTIBOT_ALIGN_DOMAINS)
        assertTrue("hcaptcha.com" in RuProtectionPolicy.RU_ANTIBOT_ALIGN_DOMAINS)
    }
}
