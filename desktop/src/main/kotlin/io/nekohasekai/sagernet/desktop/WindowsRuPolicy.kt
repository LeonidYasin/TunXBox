package io.nekohasekai.sagernet.desktop

import com.google.gson.GsonBuilder
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser

enum class WindowsNetworkMode {
    WINTUN,
    SYSTEM_PROXY,
}

data class WindowsOutboundSpec(
    val tag: String = "proxy",
    val type: String = "socks",
    val server: String,
    val serverPort: Int,
    val extras: Map<String, Any> = emptyMap(),
)

data class WindowsProfileOptions(
    val networkMode: WindowsNetworkMode = WindowsNetworkMode.WINTUN,
    val mixedPort: Int = 2080,
    val ruProtection: Boolean = true,
    val blockStun: Boolean = true,
    val directDnsServer: String = "local",
    val remoteDnsServer: String = "https://dns.google/dns-query",
    val bypassLan: Boolean = true,
    val excludedProcesses: List<String> = WindowsRuPolicy.DEFAULT_RU_PROCESSES,
    val primaryOutbound: WindowsOutboundSpec = WindowsOutboundSpec(
        tag = "proxy",
        type = "socks",
        server = "127.0.0.1",
        serverPort = 10808,
    ),
    val exitVpsOutbound: WindowsOutboundSpec? = null,
)

/**
 * Generates sing-box JSON configurations tailored for Windows (Wintun TUN or System Proxy),
 * preserving TunXBox's RU Protection, IPv6/STUN anti-leak rules, and Global Exit VPS chaining.
 */
object WindowsRuPolicy {

    val DEFAULT_RU_PROCESSES: List<String> = listOf(
        "sberbank.exe",
        "vtb.exe",
        "tbank.exe",
        "gosuslugi.exe",
        "rutube.exe",
        "kinopoisk.exe",
        "vk.exe",
        "mail.exe",
        "2gis.exe",
    )

    private val gson = GsonBuilder().setPrettyPrinting().create()

    fun buildConfigJson(options: WindowsProfileOptions): String {
        val root = JsonObject()
        root.add("log", JsonObject().apply {
            addProperty("level", "info")
            addProperty("timestamp", true)
        })
        root.add("dns", buildDnsConfig(options))
        root.add("inbounds", buildInbounds(options))
        root.add("outbounds", buildOutbounds(options))
        root.add("route", buildRoute(options))
        return gson.toJson(root)
    }

    fun buildFromDesktopState(
        state: DesktopState,
        selected: DesktopProfile,
        exitVps: DesktopProfile?,
    ): String {
        val options = WindowsProfileOptions(
            networkMode = state.networkMode,
            mixedPort = state.mixedPort,
            ruProtection = state.ruProtection,
        )
        val outbounds = JsonArray()
        val hasExit = exitVps != null && exitVps.id != selected.id && exitVps.outboundJson.isNotBlank()
        val primaryObj = JsonParser.parseString(selected.outboundJson).asJsonObject.deepCopy()
        primaryObj.addProperty("tag", "proxy")
        if (hasExit) {
            primaryObj.addProperty("detour", "exit-vps")
        } else {
            primaryObj.remove("detour")
        }
        outbounds.add(primaryObj)

        if (hasExit) {
            val exitObj = JsonParser.parseString(exitVps!!.outboundJson).asJsonObject.deepCopy()
            exitObj.addProperty("tag", "exit-vps")
            exitObj.remove("detour")
            outbounds.add(exitObj)
        }
        outbounds.add(JsonObject().apply {
            addProperty("type", "direct")
            addProperty("tag", "direct")
        })

        val root = JsonObject()
        root.add("log", JsonObject().apply {
            addProperty("level", "info")
            addProperty("timestamp", true)
        })
        root.add("dns", buildDnsConfig(options))
        root.add("inbounds", buildInbounds(options))
        root.add("outbounds", outbounds)
        root.add("route", buildRoute(options))
        return gson.toJson(root)
    }

    private fun buildDnsConfig(options: WindowsProfileOptions): JsonObject {
        val servers = JsonArray().apply {
            add(JsonObject().apply {
                addProperty("tag", "dns-remote")
                addProperty("address", options.remoteDnsServer)
                addProperty("detour", options.primaryOutbound.tag)
            })
            add(JsonObject().apply {
                addProperty("tag", "dns-direct")
                addProperty("address", options.directDnsServer)
                addProperty("detour", "direct")
            })
        }
        val rules = JsonArray().apply {
            add(JsonObject().apply {
                addProperty("outbound", "any")
                addProperty("server", "dns-direct")
            })
            if (options.ruProtection) {
                add(JsonObject().apply {
                    add("domain_suffix", stringArray(".ru", ".xn--p1ai"))
                    addProperty("server", "dns-direct")
                })
            }
        }
        return JsonObject().apply {
            add("servers", servers)
            add("rules", rules)
            addProperty("final", "dns-remote")
            if (options.ruProtection) {
                addProperty("strategy", "ipv4_only")
            }
        }
    }

    private fun buildInbounds(options: WindowsProfileOptions): JsonArray {
        val inbounds = JsonArray()
        inbounds.add(JsonObject().apply {
            addProperty("type", "mixed")
            addProperty("tag", "mixed-in")
            addProperty("listen", "127.0.0.1")
            addProperty("listen_port", options.mixedPort)
            addProperty("sniff", true)
        })
        if (options.networkMode == WindowsNetworkMode.WINTUN) {
            inbounds.add(JsonObject().apply {
                addProperty("type", "tun")
                addProperty("tag", "tun-in")
                addProperty("interface_name", "TunXBox")
                add("address", stringArray("172.19.0.1/30"))
                addProperty("mtu", 9000)
                addProperty("auto_route", true)
                addProperty("strict_route", true)
                addProperty("stack", "gvisor")
                addProperty("sniff", true)
            })
        }
        return inbounds
    }

    private fun buildOutbounds(options: WindowsProfileOptions): JsonArray {
        val outbounds = JsonArray()
        val hasExitVps = options.exitVpsOutbound != null && options.exitVpsOutbound.tag != options.primaryOutbound.tag
        outbounds.add(encodeOutbound(options.primaryOutbound, detour = if (hasExitVps) options.exitVpsOutbound!!.tag else null))
        if (hasExitVps) {
            outbounds.add(encodeOutbound(options.exitVpsOutbound!!, detour = null))
        }
        outbounds.add(JsonObject().apply {
            addProperty("type", "direct")
            addProperty("tag", "direct")
        })
        return outbounds
    }

    private fun encodeOutbound(spec: WindowsOutboundSpec, detour: String?): JsonObject {
        return JsonObject().apply {
            addProperty("type", spec.type)
            addProperty("tag", spec.tag)
            addProperty("server", spec.server)
            addProperty("server_port", spec.serverPort)
            if (!detour.isNullOrBlank()) {
                addProperty("detour", detour)
            }
            for ((k, v) in spec.extras) {
                when (v) {
                    is Boolean -> addProperty(k, v)
                    is Number -> addProperty(k, v)
                    else -> addProperty(k, v.toString())
                }
            }
        }
    }

    private fun buildRoute(options: WindowsProfileOptions): JsonObject {
        val rules = JsonArray().apply {
            add(JsonObject().apply {
                addProperty("action", "sniff")
            })
            add(JsonObject().apply {
                addProperty("protocol", "dns")
                addProperty("action", "hijack-dns")
            })
            if (options.ruProtection) {
                add(JsonObject().apply {
                    addProperty("ip_version", 6)
                    addProperty("action", "reject")
                })
                if (options.blockStun) {
                    add(JsonObject().apply {
                        addProperty("network", "udp")
                        add("port", JsonArray().apply { add(3478); add(19302) })
                        addProperty("action", "reject")
                    })
                }
            }
            if (options.bypassLan) {
                add(JsonObject().apply {
                    addProperty("ip_is_private", true)
                    addProperty("outbound", "direct")
                })
            }
            if (options.ruProtection) {
                val exeNames = options.excludedProcesses.filter { !it.contains('\\') && !it.contains('/') && it.isNotBlank() }
                val exePaths = options.excludedProcesses.filter { (it.contains('\\') || it.contains('/')) && it.isNotBlank() }
                if (exeNames.isNotEmpty()) {
                    add(JsonObject().apply {
                        add("process_name", stringArray(*exeNames.toTypedArray()))
                        addProperty("outbound", "direct")
                    })
                }
                if (exePaths.isNotEmpty()) {
                    add(JsonObject().apply {
                        add("process_path", stringArray(*exePaths.toTypedArray()))
                        addProperty("outbound", "direct")
                    })
                }
                add(JsonObject().apply {
                    add("domain_suffix", stringArray(".ru", ".xn--p1ai"))
                    addProperty("outbound", "direct")
                })
            }
        }
        return JsonObject().apply {
            addProperty("auto_detect_interface", true)
            if (options.networkMode == WindowsNetworkMode.WINTUN && options.ruProtection) {
                addProperty("find_process", true)
            }
            add("rules", rules)
            addProperty("final", options.primaryOutbound.tag)
        }
    }

    private fun stringArray(vararg values: String): JsonArray {
        val arr = JsonArray()
        values.forEach { arr.add(it) }
        return arr
    }
}
