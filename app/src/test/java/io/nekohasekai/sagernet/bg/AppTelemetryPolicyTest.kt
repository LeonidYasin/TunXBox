package io.nekohasekai.sagernet.bg

import io.nekohasekai.sagernet.fmt.TAG_BLOCK
import io.nekohasekai.sagernet.fmt.TAG_BYPASS
import io.nekohasekai.sagernet.fmt.TAG_PROXY
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppTelemetryPolicyTest {

    private fun sample(
        id: Long = 1L,
        network: String = "tcp",
        outbound: String = TAG_PROXY,
        rule: String = "final",
        destHost: String = "example.com",
        destPort: Int = 443,
        protocol: String = "tls",
        process: String = "com.example.app",
    ) = AppTelemetryPolicy.RawConnSample(
        id = id,
        network = network,
        outbound = outbound,
        rule = rule,
        destHost = destHost,
        destPort = destPort,
        protocol = protocol,
        process = process,
        uploadBytes = 128L,
        downloadBytes = 512L,
        startedMs = 1_700_000_000_000L + id,
    )

    @Test
    fun `classify detects STUN, DoH bypass, multicast-LAN, IP checker, RU telemetry, and RU host`() {
        val stun = AppTelemetryPolicy.classify(
            sample(id = 1, network = "udp", outbound = TAG_BLOCK, destHost = "stun.l.google.com", destPort = 19302, protocol = "stun"),
        )
        assertEquals(AppTelemetryPolicy.ProbeCategory.STUN_IP_PROBE, stun.category)
        assertEquals(AppTelemetryPolicy.ActionTaken.BLOCKED, stun.actionTaken)

        val doh = AppTelemetryPolicy.classify(
            sample(id = 2, outbound = TAG_BLOCK, destHost = "dns.google", destPort = 443),
        )
        assertEquals(AppTelemetryPolicy.ProbeCategory.DOH_BYPASS, doh.category)
        assertEquals(AppTelemetryPolicy.ActionTaken.BLOCKED, doh.actionTaken)
        assertEquals(
            AppTelemetryPolicy.ProbeCategory.DOH_BYPASS,
            AppTelemetryPolicy.classify(
                sample(id = 20, outbound = TAG_BLOCK, destHost = "chrome.cloudflare-dns.com", destPort = 443),
            ).category,
        )

        val lan = AppTelemetryPolicy.classify(
            sample(id = 3, network = "udp", outbound = TAG_BLOCK, destHost = "239.255.255.250", destPort = 1900, protocol = "udp"),
        )
        assertEquals(AppTelemetryPolicy.ProbeCategory.MULTICAST_LAN_SCAN, lan.category)
        assertEquals(AppTelemetryPolicy.ActionTaken.BLOCKED, lan.actionTaken)

        val ipCheck = AppTelemetryPolicy.classify(
            sample(id = 4, destHost = "api.ipify.org", destPort = 443),
        )
        assertEquals(AppTelemetryPolicy.ProbeCategory.IP_CHECKER, ipCheck.category)
        assertEquals(AppTelemetryPolicy.ActionTaken.TUNNELED, ipCheck.actionTaken)

        val ruTel = AppTelemetryPolicy.classify(
            sample(id = 5, destHost = "appmetrica.yandex.net", destPort = 443),
        )
        assertEquals(AppTelemetryPolicy.ProbeCategory.RU_TELEMETRY_ANTIFRAUD, ruTel.category)

        val ruHost = AppTelemetryPolicy.classify(
            sample(id = 6, outbound = TAG_BYPASS, rule = "rule_set=[geosite:category-ru]", destHost = "api.newbank.ru", destPort = 443),
        )
        assertEquals(AppTelemetryPolicy.ProbeCategory.RU_DIRECT_HOST, ruHost.category)
        assertEquals(AppTelemetryPolicy.ActionTaken.DIRECT_RU, ruHost.actionTaken)

        val general = AppTelemetryPolicy.classify(
            sample(id = 7, outbound = TAG_PROXY, destHost = "rr3---sn.googlevideo.com", destPort = 443),
        )
        assertEquals(AppTelemetryPolicy.ProbeCategory.TUNNEL_GENERAL, general.category)
        assertEquals(AppTelemetryPolicy.ActionTaken.TUNNELED, general.actionTaken)
    }

    @Test
    fun `shouldSuggestOrPromoteRuExclusion never auto-excludes browsers or messengers`() {
        assertTrue(AppTelemetryPolicy.isProtectedGlobalPackage("com.google.android.apps.youtube.creator"))
        assertTrue(AppTelemetryPolicy.isProtectedGlobalPackage("com.google.android.youtube.tv"))
        assertFalse(
            AppTelemetryPolicy.shouldSuggestOrPromoteRuExclusion(
                counts = AppTelemetryPolicy.AppCounts("com.android.chrome", totalEvents = 5, ruOrProbeEvents = 5, blockedEvents = 2),
                staticCatalog = emptySet(),
                manualInclude = emptySet(),
                alreadyPromoted = emptySet(),
                selfPackageName = "com.tunxbox.app",
            )
        )
        assertFalse(
            AppTelemetryPolicy.shouldSuggestOrPromoteRuExclusion(
                counts = AppTelemetryPolicy.AppCounts("org.telegram.messenger", totalEvents = 4, ruOrProbeEvents = 4, blockedEvents = 1),
                staticCatalog = emptySet(),
                manualInclude = emptySet(),
                alreadyPromoted = emptySet(),
                selfPackageName = "com.tunxbox.app",
            )
        )
    }

    @Test
    fun `shouldSuggestOrPromoteRuExclusion promotes confirmed RU apps while respecting manual choices`() {
        // Not enough evidence yet for unknown generic app
        assertFalse(
            AppTelemetryPolicy.shouldSuggestOrPromoteRuExclusion(
                counts = AppTelemetryPolicy.AppCounts("com.some.bank", totalEvents = 2, ruOrProbeEvents = 2, blockedEvents = 0),
                staticCatalog = emptySet(),
                manualInclude = emptySet(),
                alreadyPromoted = emptySet(),
            )
        )
        // Confirmed threshold (>= 3 signals and >= 60% dominance)
        assertTrue(
            AppTelemetryPolicy.shouldSuggestOrPromoteRuExclusion(
                counts = AppTelemetryPolicy.AppCounts("com.some.bank", totalEvents = 4, ruOrProbeEvents = 3, blockedEvents = 1),
                staticCatalog = emptySet(),
                manualInclude = emptySet(),
                alreadyPromoted = emptySet(),
            )
        )
        // ru.* namespace activates faster (>= 2 signals, >= 50%)
        assertTrue(
            AppTelemetryPolicy.shouldSuggestOrPromoteRuExclusion(
                counts = AppTelemetryPolicy.AppCounts("ru.newapp.shop", totalEvents = 3, ruOrProbeEvents = 2, blockedEvents = 0),
                staticCatalog = emptySet(),
                manualInclude = emptySet(),
                alreadyPromoted = emptySet(),
            )
        )
        // Never re-promotes if user manually included the package back into VPN
        assertFalse(
            AppTelemetryPolicy.shouldSuggestOrPromoteRuExclusion(
                counts = AppTelemetryPolicy.AppCounts("ru.newapp.shop", totalEvents = 10, ruOrProbeEvents = 10, blockedEvents = 1),
                staticCatalog = emptySet(),
                manualInclude = setOf("ru.newapp.shop"),
                alreadyPromoted = emptySet(),
            )
        )
    }
}
