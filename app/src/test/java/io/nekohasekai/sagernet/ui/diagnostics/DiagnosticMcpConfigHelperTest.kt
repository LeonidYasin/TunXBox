package io.nekohasekai.sagernet.ui.diagnostics

import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DiagnosticMcpConfigHelperTest {

    @Test
    fun `selectPrimaryBaseUrl prefers LAN over loopback and falls back cleanly`() {
        assertEquals(
            "http://192.168.0.101:8766",
            DiagnosticMcpConfigHelper.selectPrimaryBaseUrl(
                listOf("http://127.0.0.1:8766", "http://192.168.0.101:8766", "http://172.19.0.1:8766"),
                8766,
            ),
        )
        assertEquals(
            "http://127.0.0.1:8766",
            DiagnosticMcpConfigHelper.selectPrimaryBaseUrl(listOf("http://127.0.0.1:8766"), 8766),
        )
        assertEquals(
            "http://127.0.0.1:8770",
            DiagnosticMcpConfigHelper.selectPrimaryBaseUrl(emptyList(), 8770),
        )
    }

    @Test
    fun `compact and pretty MCP JSON configs are valid and match URL and Bearer token`() {
        val compact = DiagnosticMcpConfigHelper.buildCompactMcpConfigJson(
            "http://192.168.0.101:8766",
            "abc123",
        )
        val pretty = DiagnosticMcpConfigHelper.buildPrettyMcpConfigJson(
            "http://192.168.0.101:8766/mcp/",
            "abc123",
        )

        assertFalse(compact.contains("\n"))
        assertTrue(pretty.contains("\n"))

        listOf(compact, pretty).forEach { raw ->
            val root = JsonParser.parseString(raw).asJsonObject
            val srv = root.getAsJsonObject("mcpServers").getAsJsonObject("tunxbox")
            assertEquals("http", srv.get("type").asString)
            assertEquals("http://192.168.0.101:8766/mcp", srv.get("url").asString)
            assertEquals("Bearer abc123", srv.getAsJsonObject("headers").get("Authorization").asString)
        }
    }
}
