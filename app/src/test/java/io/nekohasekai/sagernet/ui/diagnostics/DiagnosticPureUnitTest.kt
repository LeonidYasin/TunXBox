package io.nekohasekai.sagernet.ui.diagnostics

import io.nekohasekai.sagernet.fmt.hysteria.hopPortsToSingboxList
import moe.matsuri.nb4a.utils.Util
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.zip.Deflater

/** Pure JVM tests verifying security/redaction/compression/port helpers without Robolectric Conscrypt JNI. */
class DiagnosticPureUnitTest {

    @Test
    fun logRedactorMasksSecretsAndIdentifiers() {
        val raw = """
            {"uuid":"123e4567-e89b-12d3-a456-426614174000","password":"s3cr3t","private_key":"privABC","short_id":"abcd1234"}
            https://user99:pass88@example.com/sub?token=myTokenVal&pbk=pubKeyVal
        """.trimIndent()
        val redacted = DiagnosticLogRedactor.redact(raw)
        assertFalse(redacted.contains("123e4567-e89b-12d3-a456-426614174000"))
        assertFalse(redacted.contains("s3cr3t"))
        assertFalse(redacted.contains("privABC"))
        assertFalse(redacted.contains("abcd1234"))
        assertFalse(redacted.contains("user99:pass88"))
        assertFalse(redacted.contains("myTokenVal"))
        assertFalse(redacted.contains("pubKeyVal"))
        assertTrue(redacted.contains("[REDACTED]"))
    }

    @Test
    fun mcpNetworkAndAuthGuardsEnforceLanAndBearerToken() {
        assertTrue(DiagnosticMcpProtocol.isAllowedClientIp("127.0.0.1"))
        assertTrue(DiagnosticMcpProtocol.isAllowedClientIp("::1"))
        assertTrue(DiagnosticMcpProtocol.isAllowedClientIp("192.168.1.42"))
        assertTrue(DiagnosticMcpProtocol.isAllowedClientIp("10.0.0.5"))
        assertFalse(DiagnosticMcpProtocol.isAllowedClientIp("8.8.8.8"))
        assertFalse(DiagnosticMcpProtocol.isAllowedClientIp(null))

        assertTrue(DiagnosticMcpProtocol.isAllowedHostHeader("192.168.1.10:8766", 8766))
        assertTrue(DiagnosticMcpProtocol.isAllowedHostHeader("localhost:8766", 8766))
        assertFalse(DiagnosticMcpProtocol.isAllowedHostHeader("evil.example:8766", 8766))
        assertFalse(DiagnosticMcpProtocol.isAllowedHostHeader("192.168.1.10:9999", 8766))

        assertTrue(DiagnosticMcpProtocol.isAllowedOrigin(null, "192.168.1.10:8766"))
        assertTrue(DiagnosticMcpProtocol.isAllowedOrigin("http://192.168.1.10:8766", "192.168.1.10:8766"))
        assertFalse(DiagnosticMcpProtocol.isAllowedOrigin("http://evil.example", "192.168.1.10:8766"))

        assertTrue(DiagnosticMcpProtocol.tokenMatches("tok123", mapOf("authorization" to "Bearer tok123")))
        assertFalse(DiagnosticMcpProtocol.tokenMatches("tok123", mapOf("authorization" to "Bearer wrong")))
        assertFalse(DiagnosticMcpProtocol.tokenMatches("tok123", emptyMap()))
    }

    @Test
    fun hopPortsSingleAndRangeFormatting() {
        assertEquals(listOf("443:443", "1000:2000", "8443:8443"), hopPortsToSingboxList("443,1000-2000,8443"))
    }

    @Test
    fun zlibDecompressEnforcesMaxSizeCap() {
        val raw = ByteArray(2048) { 'A'.code.toByte() }
        val baos = ByteArrayOutputStream()
        val deflater = Deflater()
        deflater.setInput(raw)
        deflater.finish()
        val buf = ByteArray(512)
        while (!deflater.finished()) {
            val n = deflater.deflate(buf)
            baos.write(buf, 0, n)
        }
        deflater.end()
        val compressed = baos.toByteArray()

        assertArrayEquals(raw, Util.zlibDecompress(compressed, maxBytes = 4096))
        try {
            Util.zlibDecompress(compressed, maxBytes = 1024)
            fail("Expected IllegalArgumentException for oversized payload")
        } catch (_: IllegalArgumentException) {
            // Expected
        }
    }
}
