package io.nekohasekai.sagernet.ui.diagnostics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DiagnosticMcpHandoffPolicyTest {

    @Test
    fun `hasAliveUiConnection detects only main UI process callbacks`() {
        assertFalse(DiagnosticMcpHandoffPolicy.hasAliveUiConnection(emptyList()))
        assertFalse(DiagnosticMcpHandoffPolicy.hasAliveUiConnection(listOf(0, 1, 4)))
        assertTrue(DiagnosticMcpHandoffPolicy.hasAliveUiConnection(listOf(1, DiagnosticMcpHandoffPolicy.UI_FOREGROUND_CONNECTION_ID)))
        assertTrue(DiagnosticMcpHandoffPolicy.hasAliveUiConnection(listOf(DiagnosticMcpHandoffPolicy.UI_BACKGROUND_CONNECTION_ID)))
    }

    @Test
    fun `shouldBgHostDiagnosticServer requires enabled flag, active service, and no live UI client`() {
        assertTrue(
            DiagnosticMcpHandoffPolicy.shouldBgHostDiagnosticServer(
                serverEnabled = true,
                serviceRunning = true,
                hasAliveUiConnection = false,
            )
        )
        assertFalse(
            DiagnosticMcpHandoffPolicy.shouldBgHostDiagnosticServer(
                serverEnabled = true,
                serviceRunning = true,
                hasAliveUiConnection = true,
            )
        )
        assertFalse(
            DiagnosticMcpHandoffPolicy.shouldBgHostDiagnosticServer(
                serverEnabled = true,
                serviceRunning = false,
                hasAliveUiConnection = false,
            )
        )
        assertFalse(
            DiagnosticMcpHandoffPolicy.shouldBgHostDiagnosticServer(
                serverEnabled = false,
                serviceRunning = true,
                hasAliveUiConnection = false,
            )
        )
    }

    @Test
    fun `retryAttemptsForWindow bounds socket handoff polling cleanly`() {
        assertEquals(0, DiagnosticMcpHandoffPolicy.retryAttemptsForWindow(0L))
        assertEquals(0, DiagnosticMcpHandoffPolicy.retryAttemptsForWindow(-100L))
        assertEquals(16, DiagnosticMcpHandoffPolicy.retryAttemptsForWindow(800L, 50L))
        assertEquals(2, DiagnosticMcpHandoffPolicy.retryAttemptsForWindow(75L, 50L))
    }
}
