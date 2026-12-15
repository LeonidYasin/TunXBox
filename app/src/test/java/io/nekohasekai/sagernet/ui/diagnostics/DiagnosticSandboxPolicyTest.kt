package io.nekohasekai.sagernet.ui.diagnostics

import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.ui.StartupApplicationShadow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = SagerNet::class, shadows = [StartupApplicationShadow::class, LogsTestShadow::class], sdk = [28])
class DiagnosticSandboxPolicyTest {

    @Test
    fun `normalizeAction accepts allowlisted actions and rejects unknown`() {
        assertEquals("runtime_env", DiagnosticSandboxPolicy.normalizeAction(" runtime_env "))
        assertEquals("byedpi_probe", DiagnosticSandboxPolicy.normalizeAction("ByeDpi_Probe"))
        assertEquals("ip_leak_check", DiagnosticSandboxPolicy.normalizeAction("ip_leak_check"))
        assertTrue(DiagnosticSandboxPolicy.ALLOWED_ACTIONS.contains("protocol_matrix_benchmark"))
        assertTrue(DiagnosticSandboxPolicy.ALLOWED_ACTIONS.contains("ip_leak_check"))

        val err = runCatching { DiagnosticSandboxPolicy.normalizeAction("shell_exec") }.exceptionOrNull()
        assertTrue(err is IllegalArgumentException)
    }

    @Test
    fun `validateByeDpiArgs allows standard flags and blocks dangerous overrides`() {
        val ok = DiagnosticSandboxPolicy.validateByeDpiArgs(listOf("-r", "1+s", "-s", "1+s", "-M", "h,d"))
        assertEquals(listOf("-r", "1+s", "-s", "1+s", "-M", "h,d"), ok)

        for (bad in listOf(
            listOf("--protect-path", "foo"),
            listOf("-p", "1080"),
            listOf("-r", "1+s;id"),
            listOf("-f", "/etc/passwd"),
        )) {
            assertTrue(
                "Expected rejection for $bad",
                runCatching { DiagnosticSandboxPolicy.validateByeDpiArgs(bad) }.isFailure,
            )
        }
    }

    @Test
    fun `sanitizeProbeHost and sanitizeProbeUrl reject unsafe schemes and control characters`() {
        assertEquals("cp.cloudflare.com", DiagnosticSandboxPolicy.sanitizeProbeHost(" cp.cloudflare.com "))
        assertTrue(runCatching { DiagnosticSandboxPolicy.sanitizeProbeHost("bad host") }.isFailure)
        assertTrue(runCatching { DiagnosticSandboxPolicy.sanitizeProbeHost("user@host") }.isFailure)

        assertEquals(
            "https://www.youtube.com/generate_204",
            DiagnosticSandboxPolicy.sanitizeProbeUrl("https://www.youtube.com/generate_204"),
        )
        assertTrue(runCatching { DiagnosticSandboxPolicy.sanitizeProbeUrl("file:///etc/hosts") }.isFailure)
        assertTrue(runCatching { DiagnosticSandboxPolicy.sanitizeProbeUrl("http://127.0.0.1/ok\nX-Inject: 1") }.isFailure)
    }

    @Test
    fun `redactBuiltConfigJson preserves non-secret topology while redacting credentials and servers`() {
        val sample = """
            {
              "dns": {"final": "dns-direct"},
              "outbounds": [
                {
                  "tag": "proxy",
                  "type": "vless",
                  "server": "198.51.100.42",
                  "server_port": 443,
                  "uuid": "123e4567-e89b-12d3-a456-426614174000",
                  "detour": "byedpi-tls_split",
                  "transport": {"type": "xhttp", "host": "cdn.secret.example", "path": "/secretpath"},
                  "tls": {
                    "enabled": true,
                    "server_name": "decoy.example.com",
                    "reality": {"enabled": true, "public_key": "pubKeyVal", "short_id": "abcd"}
                  }
                },
                {
                  "tag": "byedpi-tls_split",
                  "type": "socks",
                  "server": "127.0.0.1",
                  "server_port": 10801
                }
              ]
            }
        """.trimIndent()

        val redacted = DiagnosticSandboxPolicy.redactBuiltConfigJson(sample).toString()
        assertFalse(redacted.contains("198.51.100.42"))
        assertFalse(redacted.contains("123e4567-e89b-12d3-a456-426614174000"))
        assertFalse(redacted.contains("pubKeyVal"))
        assertFalse(redacted.contains("cdn.secret.example"))
        assertFalse(redacted.contains("decoy.example.com"))
        assertTrue(redacted.contains("127.0.0.1"))
        assertTrue(redacted.contains("byedpi-tls_split"))
        assertTrue(redacted.contains("[REDACTED]"))
        assertTrue(redacted.contains("<redacted-host>"))
    }
}
