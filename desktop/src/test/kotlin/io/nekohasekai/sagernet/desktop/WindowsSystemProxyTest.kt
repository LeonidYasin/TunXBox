package io.nekohasekai.sagernet.desktop

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WindowsSystemProxyTest {

    @Test
    fun enablesProxyAndRestoresPreviousSnapshot() {
        val commands = mutableListOf<List<String>>()
        val runner = object : CommandRunner {
            override fun run(command: List<String>, timeoutSeconds: Long): Pair<Int, String> {
                commands += command
                return if (command.take(2) == listOf("reg", "query")) {
                    0 to """
                        HKEY_CURRENT_USER\Software\Microsoft\Windows\CurrentVersion\Internet Settings
                            ProxyEnable    REG_DWORD    0x1
                            ProxyServer    REG_SZ       10.10.0.1:8888
                            ProxyOverride  REG_SZ       localhost;<local>
                    """.trimIndent()
                } else {
                    0 to "The operation completed successfully."
                }
            }
        }

        val proxy = WindowsSystemProxy(runner = runner, isWindowsOverride = true)
        assertTrue(proxy.enable(port = 2080, ruProtection = true))
        assertTrue(proxy.active)
        assertTrue(commands.any { it.contains("127.0.0.1:2080") })
        assertTrue(commands.any { cmd -> cmd.any { "*.ru" in it } })

        assertTrue(proxy.disableAndRestore())
        assertFalse(proxy.active)
        assertTrue(commands.any { it.contains("10.10.0.1:8888") })
        assertTrue(commands.any { it.contains("localhost;<local>") })
    }

    @Test
    fun bypassListOmitsRuDomainsWhenRuProtectionIsOff() {
        val withRu = WindowsSystemProxy.buildBypassList(ruProtection = true)
        val withoutRu = WindowsSystemProxy.buildBypassList(ruProtection = false)
        assertTrue("*.ru" in withRu)
        assertFalse("*.ru" in withoutRu)
        assertEquals("*.ru", withRu.split(';').firstOrNull { it == "*.ru" })
    }
}
