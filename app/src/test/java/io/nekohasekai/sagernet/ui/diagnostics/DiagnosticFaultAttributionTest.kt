package io.nekohasekai.sagernet.ui.diagnostics

import io.nekohasekai.sagernet.group.SubscriptionFailureCategory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DiagnosticFaultAttributionTest {

    @Test fun configCompatibilityFailureIsAttributedToAppOrConfig() {
        val report = ExtendedConnectionDiagnostics.Report(
            profile = 1L,
            at = 1_000L,
            network = "WIFI",
            ipv4 = 0,
            ipv6 = 0,
            sni = false,
            alpn = false,
            customCa = false,
            ech = false,
            insecure = false,
            reality = false,
            chainLength = 0,
            certExpiry = null,
            steps = listOf(
                ExtendedConnectionDiagnostics.Step(
                    "CONFIG_COMPATIBILITY",
                    "FAIL",
                    5L,
                    SubscriptionFailureCategory.UNSUPPORTED,
                ),
            ),
        )
        val assessment = DiagnosticFaultAttribution.assess(null, report)
        assertEquals(FaultSide.APP_OR_CONFIG, assessment.side)
        assertEquals("CONFIG_COMPATIBILITY", assessment.failingStep)
    }

    @Test fun tcpOrRealityFailureAfterConfigAndDnsPassIsAttributedToExternalSide() {
        val report = ExtendedConnectionDiagnostics.Report(
            profile = 1L,
            at = 1_000L,
            network = "WIFI",
            ipv4 = 1,
            ipv6 = 0,
            sni = true,
            alpn = true,
            customCa = false,
            ech = false,
            insecure = false,
            reality = true,
            chainLength = 0,
            certExpiry = null,
            steps = listOf(
                ExtendedConnectionDiagnostics.Step("CONFIG_COMPATIBILITY", "PASS", 4L),
                ExtendedConnectionDiagnostics.Step("PHYSICAL_BINDING", "PASS", 1L),
                ExtendedConnectionDiagnostics.Step("ENDPOINT_DNS", "PASS", 12L),
                ExtendedConnectionDiagnostics.Step("ENDPOINT_TCP_V4", "PASS", 18L),
                ExtendedConnectionDiagnostics.Step(
                    "PROFILE_URL_1",
                    "FAIL",
                    400L,
                    SubscriptionFailureCategory.REALITY,
                ),
            ),
        )
        val assessment = DiagnosticFaultAttribution.assess(null, report)
        assertEquals(FaultSide.EXTERNAL_OR_NETWORK, assessment.side)
        assertEquals("PROFILE_URL_1", assessment.failingStep)
        assertTrue(assessment.verifiedSteps.contains("ENDPOINT_TCP_V4"))
    }

    @Test fun expiredCertificateIsFlaggedAsDeviceClockOrExternalCert() {
        val diag = ConnectionDiagnostic(
            profile = 7L,
            at = 2_000L,
            stage = DiagnosticStage.URL_TEST,
            category = SubscriptionFailureCategory.TLS_TIME,
        )
        assertEquals(FaultSide.DEVICE_CLOCK_OR_NETWORK, DiagnosticFaultAttribution.assess(diag).side)
    }
}
