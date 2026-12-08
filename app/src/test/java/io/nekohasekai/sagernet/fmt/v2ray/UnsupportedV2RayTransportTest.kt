package io.nekohasekai.sagernet.fmt.v2ray

import org.junit.Assert.*
import org.junit.Test

class UnsupportedV2RayTransportTest {
    @Test fun xhttpAndSplitHttpBuildXhttpTransportInsteadOfTcp() {
        for (transport in listOf("xhttp", "splithttp")) {
            val bean = VMessBean().apply {
                type = transport
                host = "cdn.example.com"
                path = "/xhttp-path"
                earlyDataHeaderName = "stream-up"
            }
            val built = buildSingBoxOutboundStreamSettings(bean)
            assertTrue(built is moe.matsuri.nb4a.SingBoxOptions.V2RayTransportOptions_XHTTPOptions)
            val xhttp = built as moe.matsuri.nb4a.SingBoxOptions.V2RayTransportOptions_XHTTPOptions
            assertEquals("xhttp", xhttp.type)
            assertEquals("cdn.example.com", xhttp.host)
            assertEquals("/xhttp-path", xhttp.path)
            assertEquals("stream-up", xhttp.mode)
        }
    }

    @Test fun unknownBuilderFailsInsteadOfReturningTcp() {
        for (transport in listOf("kcp", "mkcp", "domainsocket", "future-transport")) {
            val bean = VMessBean().apply { type = transport }
            val error = assertThrows(IllegalArgumentException::class.java) {
                buildSingBoxOutboundStreamSettings(bean)
            }
            assertTrue(error.message!!.contains("no TCP fallback"))
        }
    }

    @Test fun plainTcpKeepsItsIntentionalNullTransport() {
        val bean = VMessBean().apply { type = "tcp" }
        assertNull(buildSingBoxOutboundStreamSettings(bean))
    }

    @Test fun diagnosticDoesNotEchoArbitraryUserData() {
        val secret = "https://example.invalid/sub/synthetic-secret?token=synthetic-token"
        val error = assertThrows(IllegalArgumentException::class.java) {
            UnsupportedV2RayTransport.reject(secret)
        }
        assertTrue(error.message!!.contains("unknown"))
        assertFalse(error.message!!.contains("synthetic-secret"))
        assertFalse(error.message!!.contains("synthetic-token"))
    }

    @Test fun parseXhttpExtraModeExtractsModeFromExtraJsonOnly() {
        assertEquals("stream-one", parseXhttpExtraMode("""{"mode":"stream-one","xPaddingBytes":"100-1000"}"""))
        assertNull(parseXhttpExtraMode("""{"xPaddingBytes":"100-1000"}"""))
        assertNull(parseXhttpExtraMode("not-json"))
        assertNull(parseXhttpExtraMode(null))
    }
}
