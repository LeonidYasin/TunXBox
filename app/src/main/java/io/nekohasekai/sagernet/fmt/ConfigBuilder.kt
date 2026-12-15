package io.nekohasekai.sagernet.fmt

import android.widget.Toast
import io.nekohasekai.sagernet.*
import io.nekohasekai.sagernet.bg.RuProtectionPolicy
import io.nekohasekai.sagernet.bg.VpnService
import io.nekohasekai.sagernet.byedpi.ByeDpiPreset
import io.nekohasekai.sagernet.byedpi.ByeDpiPresets
import io.nekohasekai.sagernet.byedpi.ByeDpiProfileStore
import io.nekohasekai.sagernet.byedpi.ByeDpiServiceSpec
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.database.ProxyEntity.Companion.TYPE_CONFIG
import io.nekohasekai.sagernet.database.SagerDatabase
import io.nekohasekai.sagernet.fmt.ConfigBuildResult.IndexEntity
import io.nekohasekai.sagernet.fmt.hysteria.HysteriaBean
import io.nekohasekai.sagernet.fmt.hysteria.buildSingBoxOutboundHysteriaBean
import io.nekohasekai.sagernet.fmt.internal.ChainBean
import io.nekohasekai.sagernet.fmt.shadowsocks.ShadowsocksBean
import io.nekohasekai.sagernet.fmt.shadowsocks.buildSingBoxOutboundShadowsocksBean
import io.nekohasekai.sagernet.fmt.socks.SOCKSBean
import io.nekohasekai.sagernet.fmt.socks.buildSingBoxOutboundSocksBean
import io.nekohasekai.sagernet.fmt.ssh.SSHBean
import io.nekohasekai.sagernet.fmt.ssh.buildSingBoxOutboundSSHBean
import io.nekohasekai.sagernet.fmt.tuic.TuicBean
import io.nekohasekai.sagernet.fmt.tuic.buildSingBoxOutboundTuicBean
import io.nekohasekai.sagernet.fmt.v2ray.StandardV2RayBean
import io.nekohasekai.sagernet.fmt.v2ray.buildSingBoxOutboundStandardV2RayBean
import io.nekohasekai.sagernet.fmt.wireguard.WireGuardBean
import io.nekohasekai.sagernet.fmt.wireguard.buildSingBoxOutboundWireguardBean
import io.nekohasekai.sagernet.ktx.isIpAddress
import io.nekohasekai.sagernet.ktx.mkPort
import io.nekohasekai.sagernet.utils.PackageCache
import moe.matsuri.nb4a.*
import moe.matsuri.nb4a.SingBoxOptions.*
import moe.matsuri.nb4a.plugin.Plugins
import moe.matsuri.nb4a.proxy.anytls.AnyTLSBean
import moe.matsuri.nb4a.proxy.anytls.buildSingBoxOutboundAnyTLSBean
import moe.matsuri.nb4a.proxy.config.ConfigBean
import moe.matsuri.nb4a.proxy.shadowtls.ShadowTLSBean
import moe.matsuri.nb4a.proxy.shadowtls.buildSingBoxOutboundShadowTLSBean
import moe.matsuri.nb4a.utils.JavaUtil.gson
import moe.matsuri.nb4a.utils.Util
import moe.matsuri.nb4a.utils.listByLineOrComma
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

const val TAG_MIXED = "mixed-in"

const val TAG_PROXY = "proxy"
const val TAG_DIRECT = "direct"
const val TAG_BYPASS = "bypass"
const val TAG_BLOCK = "block"

const val LOCALHOST = "127.0.0.1"

class ConfigBuildResult(
    var config: String,
    var externalIndex: List<IndexEntity>,
    var mainEntId: Long,
    var trafficMap: Map<String, List<ProxyEntity>>,
    var profileTagMap: Map<Long, String>,
    val selectorGroupId: Long,
    val byeDpiServices: List<ByeDpiServiceSpec> = emptyList(),
) {
    data class IndexEntity(var chain: LinkedHashMap<Int, ProxyEntity>)
}

fun buildConfig(
    proxy: ProxyEntity,
    forTest: Boolean = false,
    forExport: Boolean = false,
    byeDpiOverridePresetId: String? = null,
): ConfigBuildResult {

    if (proxy.type == TYPE_CONFIG) {
        val bean = proxy.requireBean() as ConfigBean
        if (bean.type == 0) {
            return ConfigBuildResult(
                bean.config,
                listOf(),
                proxy.id, //
                mapOf(TAG_PROXY to listOf(proxy)), //
                mapOf(proxy.id to TAG_PROXY), //
                -1L
            )
        }
    }

    val trafficMap = HashMap<String, List<ProxyEntity>>()
    val tagMap = HashMap<Long, String>()
    val globalOutbounds = HashMap<Long, String>()
    val selectorNames = ArrayList<String>()
    val group = SagerDatabase.groupDao.getById(proxy.groupId)
    val globalExitEntity = if (!forExport && DataStore.globalExitProxyEnabled) {
        val exitId = DataStore.globalExitProxy
        if (exitId <= 0L) {
            throw IllegalStateException("Global Exit VPS is enabled, but no VPS profile is selected")
        }
        SagerDatabase.proxyDao.getById(exitId)
            ?: throw IllegalStateException("Selected Global Exit VPS profile #$exitId no longer exists")
    } else {
        null
    }

    fun ProxyEntity.resolveChainInternal(): MutableList<ProxyEntity> {
        val bean = requireBean()
        if (bean is ChainBean) {
            val beans = SagerDatabase.proxyDao.getEntities(bean.proxies)
            val beansMap = beans.associateBy { it.id }
            val beanList = ArrayList<ProxyEntity>()
            for (proxyId in bean.proxies) {
                val item = beansMap[proxyId] ?: continue
                beanList.addAll(item.resolveChainInternal())
            }
            return beanList.asReversed()
        }
        return mutableListOf(this)
    }

    fun selectorName(name_: String): String {
        var name = name_
        var count = 0
        while (selectorNames.contains(name)) {
            count++
            name = "$name_-$count"
        }
        selectorNames.add(name)
        return name
    }

    fun ProxyEntity.resolveChain(): MutableList<ProxyEntity> {
        val thisGroup = SagerDatabase.groupDao.getById(groupId)
        val frontProxy = thisGroup?.frontProxy?.let { SagerDatabase.proxyDao.getById(it) }
        val landingProxy = thisGroup?.landingProxy?.let { SagerDatabase.proxyDao.getById(it) }
        val list = resolveChainInternal()
        if (frontProxy != null) {
            list.add(frontProxy)
        }
        if (landingProxy != null) {
            list.add(0, landingProxy)
        }
        if (globalExitEntity != null &&
            id != globalExitEntity.id &&
            list.none { it.id == globalExitEntity.id }
        ) {
            val exitHops = globalExitEntity.resolveChainInternal()
            val nonDuplicate = exitHops.filter { hop -> hop.id != id && list.none { it.id == hop.id } }
            list.addAll(0, nonDuplicate)
        }
        return list
    }

    val extraRules = if (forTest) listOf() else SagerDatabase.rulesDao.enabledRules()
    val extraProxies =
        if (forTest) mapOf() else SagerDatabase.proxyDao.getEntities(extraRules.mapNotNull { rule ->
            rule.outbound.takeIf { it > 0 && it != proxy.id }
        }.toHashSet().toList()).associateBy { it.id }
    val buildSelector = !forTest && group?.isSelector == true && !forExport
    val userDNSRuleList = mutableListOf<DNSRule_DefaultOptions>()
    val domainListDNSDirectForce = mutableListOf<String>()
    val bypassDNSBeans = hashSetOf<AbstractBean>()
    val isVPN = DataStore.serviceMode == Key.MODE_VPN
    val bind = if (!forTest && DataStore.allowAccess) "0.0.0.0" else LOCALHOST
    val configuredRemoteDns = DataStore.remoteDns.split("\n")
        .mapNotNull { dns -> dns.trim().takeIf { it.isNotBlank() && !it.startsWith("#") } }
    val configuredDirectDns = DataStore.directDns.split("\n")
        .mapNotNull { dns -> dns.trim().takeIf { it.isNotBlank() && !it.startsWith("#") } }
    val isStandaloneByeDpi = !forExport &&
        globalExitEntity == null &&
        ByeDpiPresets.isStandaloneByeDpiBean(runCatching { proxy.requireBean() }.getOrNull())
    val ruOptions = RuProtectionPolicy.resolveConfigOptions(
        ruProtectionEnabled = DataStore.ruProtection,
        forTest = forTest,
        forExport = forExport,
        isStandaloneByeDpi = isStandaloneByeDpi,
        isVpnMode = isVPN,
        allowAccess = DataStore.allowAccess,
        appendHttpProxy = DataStore.appendHttpProxy,
        enableFakeDns = DataStore.enableFakeDns,
        configuredIpv6Mode = DataStore.ipv6Mode,
        configuredDirectDns = configuredDirectDns,
    )
    val ruProtection = ruOptions.ruProtectionActive
    val directDNS = ruOptions.directDnsServers
    val remoteDns = RuProtectionPolicy.resolveRemoteDnsServers(configuredRemoteDns, ruProtection)
    val enableDnsRouting = DataStore.enableDnsRouting || ruProtection
    val useFakeDns = ruOptions.useFakeDns
    val needSniff = DataStore.trafficSniffing > 0 || ruOptions.forceSniffing
    val needSniffOverride = DataStore.trafficSniffing == 2
    val externalIndexMap = ArrayList<IndexEntity>()
    val byeDpiServices = LinkedHashMap<String, ByeDpiServiceSpec>()
    val byeDpiDetourTags = LinkedHashMap<String, String>()
    val ipv6Mode = ruOptions.effectiveIpv6Mode

    fun genDomainStrategy(noAsIs: Boolean): String {
        return when {
            !noAsIs -> ""
            ipv6Mode == IPv6Mode.DISABLE -> "ipv4_only"
            ipv6Mode == IPv6Mode.PREFER -> "prefer_ipv6"
            ipv6Mode == IPv6Mode.ONLY -> "ipv6_only"
            else -> "prefer_ipv4"
        }
    }

    return MyOptions().apply {
        if (!forTest && DataStore.enableClashAPI) experimental = ExperimentalOptions().apply {
            clash_api = ClashAPIOptions().apply {
                external_controller = "127.0.0.1:9090"
                external_ui = "../files/yacd"
            }
        }

        log = LogOptions().apply {
            level = when (DataStore.logLevel) {
                0 -> "panic"
                1 -> "warn"
                2 -> "info"
                3 -> "debug"
                4 -> "trace"
                else -> "info"
            }
        }

        dns = DNSOptions().apply {
            servers = mutableListOf()
            rules = mutableListOf()
            independent_cache = true
        }

        fun autoDnsDomainStrategy(s: String): String? {
            if (s.isNotEmpty()) {
                return s
            }
            return when (ipv6Mode) {
                IPv6Mode.DISABLE -> "ipv4_only"
                IPv6Mode.ENABLE -> "prefer_ipv4"
                IPv6Mode.PREFER -> "prefer_ipv6"
                IPv6Mode.ONLY -> "ipv6_only"
                else -> null
            }
        }

        inbounds = mutableListOf()

        if (!forTest) {
            if (isVPN) inbounds.add(Inbound_TunOptions().apply {
                type = "tun"
                tag = "tun-in"
                stack = when (DataStore.tunImplementation) {
                    TunImplementation.GVISOR -> "gvisor"
                    TunImplementation.SYSTEM -> "system"
                    else -> "mixed"
                }
                endpoint_independent_nat = true
                mtu = DataStore.mtu
                domain_strategy = genDomainStrategy(DataStore.resolveDestination)
                sniff = needSniff
                sniff_override_destination = needSniffOverride
                when (ipv6Mode) {
                    IPv6Mode.DISABLE -> {
                        inet4_address = listOf(VpnService.PRIVATE_VLAN4_CLIENT + "/28")
                        if (RuProtectionPolicy.shouldCaptureAndBlockIpv6InTun(isVPN, ipv6Mode)) {
                            inet6_address = listOf(VpnService.PRIVATE_VLAN6_CLIENT + "/126")
                        }
                    }

                    IPv6Mode.ONLY -> {
                        inet6_address = listOf(VpnService.PRIVATE_VLAN6_CLIENT + "/126")
                    }

                    else -> {
                        inet4_address = listOf(VpnService.PRIVATE_VLAN4_CLIENT + "/28")
                        inet6_address = listOf(VpnService.PRIVATE_VLAN6_CLIENT + "/126")
                    }
                }
            })
            if (ruOptions.includeMixedInbound) {
                inbounds.add(Inbound_MixedOptions().apply {
                    type = "mixed"
                    tag = TAG_MIXED
                    listen = bind
                    listen_port = DataStore.mixedPort
                    domain_strategy = genDomainStrategy(DataStore.resolveDestination)
                    sniff = needSniff
                    sniff_override_destination = needSniffOverride
                })
            }
        }

        outbounds = mutableListOf()
        val byeDpiDetourOutbounds = mutableListOf<Outbound_SocksOptions>()

        fun ensureByeDpiPort(preset: ByeDpiPreset): Int {
            return byeDpiServices.getOrPut(preset.id) {
                ByeDpiServiceSpec(
                    port = mkPort(),
                    presetId = preset.id,
                    args = preset.args,
                )
            }.port
        }

        fun ensureByeDpiDetourOutbound(preset: ByeDpiPreset): String {
            return byeDpiDetourTags.getOrPut(preset.id) {
                val port = ensureByeDpiPort(preset)
                val detourTag = "byedpi-${preset.id}-$port"
                byeDpiDetourOutbounds.add(Outbound_SocksOptions().apply {
                    type = "socks"
                    tag = detourTag
                    server = LOCALHOST
                    server_port = port
                })
                detourTag
            }
        }

        // init routing object
        route = RouteOptions().apply {
            auto_detect_interface = !forTest || DataStore.serviceState.started
            find_process = !forTest && (DataStore.appMonitorEnabled || ruProtection)
            rules = mutableListOf()
            rule_set = mutableListOf()
        }

        // returns outbound tag
        fun buildChain(
            chainId: Long, entity: ProxyEntity
        ): String {
            val profileList = entity.resolveChain()
            val chainTrafficSet = HashSet<ProxyEntity>().apply {
                plusAssign(profileList)
                add(entity)
            }

            var currentOutbound: SingBoxOption
            lateinit var pastOutbound: SingBoxOption
            lateinit var pastInboundTag: String
            var pastEntity: ProxyEntity? = null
            val externalChainMap = LinkedHashMap<Int, ProxyEntity>()
            externalIndexMap.add(IndexEntity(externalChainMap))
            val chainOutbounds = ArrayList<SingBoxOption>()

            // chainTagOut: v2ray outbound tag for this chain
            var chainTagOut = ""
            val chainTag = "c-$chainId"
            var muxApplied = false

            val defaultServerDomainStrategy = SingBoxOptionsUtil.domainStrategy("server")

            profileList.forEachIndexed { index, proxyEntity ->
                val bean = proxyEntity.requireBean()

                // tagOut: v2ray outbound tag for a profile
                // profile2 (in) (global)   tag g-(id)
                // profile1                 tag (chainTag)-(id)
                // profile0 (out)           tag (chainTag)-(id) / single: "proxy"
                var tagOut = "$chainTag-${proxyEntity.id}"

                // needGlobal: can only contain one?
                var needGlobal = false

                // first profile set as global
                if (index == profileList.lastIndex) {
                    needGlobal = true
                    tagOut = "g-" + proxyEntity.id
                    bypassDNSBeans += proxyEntity.requireBean()
                }

                // last profile set as "proxy"
                if (chainId == 0L && index == 0) {
                    tagOut = TAG_PROXY
                }

                // selector human readable name
                if (buildSelector && index == 0) {
                    tagOut = selectorName(bean.displayName())
                }


                // chain rules
                if (index > 0) {
                    // chain route/proxy rules
                    if (pastEntity!!.needExternal()) {
                        route.rules.add(Rule_DefaultOptions().apply {
                            inbound = listOf(pastInboundTag)
                            outbound = tagOut
                        })
                    } else {
                        pastOutbound._hack_config_map["detour"] = tagOut
                    }
                } else {
                    // index == 0 means last profile in chain / not chain
                    chainTagOut = tagOut
                }

                // now tagOut is determined
                if (needGlobal) {
                    globalOutbounds[proxyEntity.id]?.let {
                        if (index == 0) chainTagOut = it // single, duplicate chain
                        return@forEachIndexed
                    }
                    globalOutbounds[proxyEntity.id] = tagOut
                }

                var appliedByeDpiDetour = false
                var isStandaloneByeDpiTarget = false
                if (proxyEntity.needExternal()) { // externel outbound
                    val localPort = mkPort()
                    externalChainMap[localPort] = proxyEntity
                    currentOutbound = Outbound_SocksOptions().apply {
                        type = "socks"
                        server = LOCALHOST
                        server_port = localPort
                    }
                } else if (index == profileList.lastIndex && ByeDpiPresets.isStandaloneByeDpiBean(bean) && !forExport) {
                    val preset = ByeDpiProfileStore.resolveEffectivePreset(entity, bean, byeDpiOverridePresetId)
                        ?: ByeDpiPresets.defaultStandalonePreset()
                    val localPort = ensureByeDpiPort(preset)
                    isStandaloneByeDpiTarget = true
                    currentOutbound = Outbound_SocksOptions().apply {
                        type = "socks"
                        server = LOCALHOST
                        server_port = localPort
                    }
                } else {
                    // internal outbound

                    currentOutbound = when (bean) {
                        is ConfigBean -> CustomSingBoxOption(bean.config)

                        is ShadowTLSBean -> // before StandardV2RayBean
                            buildSingBoxOutboundShadowTLSBean(bean)

                        is StandardV2RayBean -> // http/trojan/vmess/vless
                            buildSingBoxOutboundStandardV2RayBean(bean)

                        is HysteriaBean ->
                            buildSingBoxOutboundHysteriaBean(bean)

                        is TuicBean ->
                            buildSingBoxOutboundTuicBean(bean)

                        is SOCKSBean ->
                            buildSingBoxOutboundSocksBean(bean)

                        is ShadowsocksBean ->
                            buildSingBoxOutboundShadowsocksBean(bean)

                        is WireGuardBean ->
                            buildSingBoxOutboundWireguardBean(bean)

                        is SSHBean ->
                            buildSingBoxOutboundSSHBean(bean)

                        is AnyTLSBean ->
                            buildSingBoxOutboundAnyTLSBean(bean)

                        else -> throw IllegalStateException("can't reach")
                    }

                    // internal mux
                    if (!muxApplied) {
                        val muxObj = proxyEntity.singMux()
                        if (muxObj != null && muxObj.enabled) {
                            muxApplied = true
                            currentOutbound._hack_config_map["multiplex"] = muxObj.asMap()
                        }
                    }

                    if (index == profileList.lastIndex && !forExport && ByeDpiPresets.supportsByeDpiBean(bean)) {
                        val preset = ByeDpiProfileStore.resolveEffectivePreset(entity, bean, byeDpiOverridePresetId)
                            ?: if (entity.id != proxyEntity.id) {
                                ByeDpiProfileStore.resolveEffectivePreset(proxyEntity, bean, byeDpiOverridePresetId)
                            } else {
                                null
                            }
                        if (preset != null) {
                            currentOutbound._hack_config_map["detour"] = ensureByeDpiDetourOutbound(preset)
                            appliedByeDpiDetour = true
                        }
                    }
                }

                // internal & external
                currentOutbound.apply {
                    // udp over tcp
                    try {
                        val sUoT = bean.javaClass.getField("sUoT").get(bean)
                        if (sUoT is Boolean && sUoT) {
                            _hack_config_map["udp_over_tcp"] = true
                        }
                    } catch (_: Exception) {
                    }

                    // domain_strategy
                    pastEntity?.takeIf { it.id != globalExitEntity?.id }?.requireBean()?.apply {
                        // don't loopback
                        if (defaultServerDomainStrategy != "" && !serverAddress.isIpAddress()) {
                            domainListDNSDirectForce.add("full:$serverAddress")
                        }
                    }
                    if (appliedByeDpiDetour || isStandaloneByeDpiTarget ||
                        (!forTest && !forExport && index == profileList.lastIndex && bean !is ConfigBean)
                    ) {
                        // Resolve target/server domain inside sing-box via physical direct DNS so
                        // `libbyedpi.so` and detoured DNS never rely on `outbound: ["any"]` or netd/FakeDNS.
                        val strategy = defaultServerDomainStrategy.ifEmpty {
                            genDomainStrategy(true).ifEmpty { "prefer_ipv4" }
                        }
                        _hack_config_map["domain_resolver"] = mapOf(
                            "server" to "dns-direct",
                            "strategy" to strategy,
                        )
                    } else {
                        _hack_config_map["domain_strategy"] = when {
                            forTest -> ""
                            else -> defaultServerDomainStrategy
                        }
                    }

                    _hack_config_map["tag"] = tagOut

                    _hack_custom_config = bean.customOutboundJson
                }

                // External proxy need a dokodemo-door inbound to forward the traffic
                // For external proxy software, their traffic must goes to v2ray-core to use protected fd.
                bean.finalAddress = bean.serverAddress
                bean.finalPort = bean.serverPort
                if (bean.canMapping() && proxyEntity.needExternal()) {
                    // With ss protect, don't use mapping
                    var needExternal = true
                    if (index == profileList.lastIndex) {
                        val pluginId = when (bean) {
                            is HysteriaBean -> if (bean.protocolVersion == 1) "hysteria-plugin" else "hysteria2-plugin"
                            else -> ""
                        }
                        if (Plugins.isUsingMatsuriExe(pluginId)) {
                            needExternal = false
                        } else if (Plugins.getPluginExternal(pluginId) != null) {
                            throw Exception("You are using an unsupported $pluginId, please download the correct plugin.")
                        }
                    }
                    if (needExternal) {
                        val mappingPort = mkPort()
                        bean.finalAddress = LOCALHOST
                        bean.finalPort = mappingPort

                        inbounds.add(Inbound_DirectOptions().apply {
                            type = "direct"
                            listen = LOCALHOST
                            listen_port = mappingPort
                            tag = "$chainTag-mapping-${proxyEntity.id}"

                            override_address = bean.serverAddress
                            override_port = bean.serverPort

                            pastInboundTag = tag

                            // no chain rule and not outbound, so need to set to direct
                            if (index == profileList.lastIndex) {
                                route.rules.add(Rule_DefaultOptions().apply {
                                    inbound = listOf(tag)
                                    outbound = TAG_DIRECT
                                })
                            }
                        })
                    }
                }

                outbounds.add(currentOutbound)
                chainOutbounds.add(currentOutbound)
                pastOutbound = currentOutbound
                pastEntity = proxyEntity
            }

            trafficMap[chainTagOut] = chainTrafficSet.toList()
            return chainTagOut
        }

        // build outbounds
        if (buildSelector) {
            val list = group.id.let { SagerDatabase.proxyDao.getByGroup(it) }
            list.forEach {
                tagMap[it.id] = buildChain(it.id, it)
            }
            outbounds.add(0, Outbound_SelectorOptions().apply {
                type = "selector"
                tag = TAG_PROXY
                default_ = tagMap[proxy.id]
                outbounds = tagMap.values.toList()
            })
        } else {
            buildChain(0, proxy)
        }
        // build outbounds from route item
        extraProxies.forEach { (key, p) ->
            tagMap[key] = buildChain(key, p)
        }

        if (ruProtection) {
            // Anti-leak shields before user rules: route through block outbound so tracker records process & host.
            route.rules.add(Rule_DefaultOptions().apply {
                protocol = listOf("stun")
                outbound = TAG_BLOCK
            })
            route.rules.add(Rule_DefaultOptions().apply {
                network = listOf("udp")
                port = RuProtectionPolicy.STUN_UDP_PORTS
                port_range = RuProtectionPolicy.STUN_UDP_PORT_RANGES
                outbound = TAG_BLOCK
            })
            val clientInbounds = buildList {
                if (isVPN) add("tun-in")
                if (ruOptions.includeMixedInbound) add(TAG_MIXED)
            }
            if (clientInbounds.isNotEmpty()) {
                route.rules.add(Rule_DefaultOptions().apply {
                    inbound = clientInbounds
                    port = RuProtectionPolicy.THIRD_PARTY_DOH_PORTS
                    domain = RuProtectionPolicy.THIRD_PARTY_DOH_DOMAINS
                    outbound = TAG_BLOCK
                })
                route.rules.add(Rule_DefaultOptions().apply {
                    inbound = clientInbounds
                    port = RuProtectionPolicy.THIRD_PARTY_DOH_PORTS
                    ip_cidr = RuProtectionPolicy.THIRD_PARTY_DOH_CIDRS
                    outbound = TAG_BLOCK
                })
            }
        }

        // apply user rules
        for (rule in extraRules) {
            if (rule.packages.isNotEmpty()) {
                PackageCache.awaitLoadSync()
            }
            val uidList = rule.packages.map {
                if (!isVPN) {
                    Toast.makeText(
                        SagerNet.application,
                        SagerNet.application.getString(R.string.route_need_vpn, rule.displayName()),
                        Toast.LENGTH_SHORT
                    ).show()
                }
                PackageCache[it]?.takeIf { uid -> uid >= 1000 }
            }.toHashSet().filterNotNull()
            val ruleSets = mutableListOf<RuleSet>()

            val ruleObj = Rule_DefaultOptions().apply {
                if (uidList.isNotEmpty()) {
                    PackageCache.awaitLoadSync()
                    user_id = uidList
                }
                var domainList: List<String>? = null
                if (rule.domains.isNotBlank()) {
                    domainList = rule.domains.listByLineOrComma()
                    makeSingBoxRule(domainList, false)
                }
                if (rule.ip.isNotBlank()) {
                    makeSingBoxRule(rule.ip.listByLineOrComma(), true)
                }

                if (rule_set != null) generateRuleSet(rule_set, ruleSets)

                if (rule.port.isNotBlank()) {
                    port = mutableListOf<Int>()
                    port_range = mutableListOf<String>()
                    rule.port.listByLineOrComma().map {
                        if (it.contains(":")) {
                            port_range.add(it)
                        } else {
                            it.toIntOrNull()?.apply { port.add(this) }
                        }
                    }
                }
                if (rule.sourcePort.isNotBlank()) {
                    source_port = mutableListOf<Int>()
                    source_port_range = mutableListOf<String>()
                    rule.sourcePort.listByLineOrComma().map {
                        if (it.contains(":")) {
                            source_port_range.add(it)
                        } else {
                            it.toIntOrNull()?.apply { source_port.add(this) }
                        }
                    }
                }
                if (rule.network.isNotBlank()) {
                    network = listOf(rule.network)
                }
                if (rule.source.isNotBlank()) {
                    source_ip_cidr = rule.source.listByLineOrComma()
                }
                if (rule.protocol.isNotBlank()) {
                    protocol = rule.protocol.listByLineOrComma()
                }

                fun makeDnsRuleObj(): DNSRule_DefaultOptions {
                    return DNSRule_DefaultOptions().apply {
                        if (uidList.isNotEmpty()) user_id = uidList
                        domainList?.let { makeSingBoxRule(it) }
                    }
                }

                when (rule.outbound) {
                    -1L -> {
                        userDNSRuleList += makeDnsRuleObj().apply { server = "dns-direct" }
                    }

                    0L -> {
                        if (useFakeDns) userDNSRuleList += makeDnsRuleObj().apply {
                            server = "dns-fake"
                            inbound = listOf("tun-in")
                        }
                        userDNSRuleList += makeDnsRuleObj().apply {
                            server = "dns-remote"
                        }
                    }

                    -2L -> {
                        userDNSRuleList += makeDnsRuleObj().apply {
                            server = "dns-block"
                            disable_cache = true
                        }
                    }
                }

                outbound = when (val outId = rule.outbound) {
                    0L -> TAG_PROXY
                    -1L -> TAG_BYPASS
                    -2L -> TAG_BLOCK
                    else -> if (outId == proxy.id) TAG_PROXY else tagMap[outId] ?: ""
                }

                _hack_custom_config = rule.config
            }

            if (!ruleObj.checkEmpty()) {
                if (ruleObj.outbound.isNullOrBlank()) {
                    Toast.makeText(
                        SagerNet.application,
                        "Warning: " + rule.displayName() + ": A non-existent outbound was specified.",
                        Toast.LENGTH_LONG
                    ).show()
                } else {
                    // block 改用新的写法
                    if (ruleObj.outbound == TAG_BLOCK) {
                        ruleObj.outbound = null
                        ruleObj.action = "reject"
                    }
                    route.rules.add(ruleObj)
                    route.rule_set.addAll(ruleSets)
                }
            }
        }

        if (ruProtection) {
            val ruRuleSets = mutableListOf<RuleSet>()
            val ruDomains = RuProtectionPolicy.RU_DOMAIN_SUFFIXES + RuProtectionPolicy.RU_RULE_SET_DOMAINS
            route.rules.add(Rule_DefaultOptions().apply {
                makeSingBoxRule(ruDomains, false)
                rule_set?.let { generateRuleSet(it, ruRuleSets) }
                outbound = TAG_BYPASS
            })
            route.rules.add(Rule_DefaultOptions().apply {
                makeSingBoxRule(RuProtectionPolicy.RU_RULE_SET_IPS, true)
                rule_set?.let { generateRuleSet(it, ruRuleSets) }
                outbound = TAG_BYPASS
            })
            route.rule_set.addAll(ruRuleSets)
            userDNSRuleList += DNSRule_DefaultOptions().apply {
                makeSingBoxRule(ruDomains)
                server = "dns-direct"
            }
        }

        // 对 rule_set tag 去重
        if (route.rule_set != null) {
            route.rule_set = route.rule_set.distinctBy { it.tag }
        }

        outbounds.addAll(byeDpiDetourOutbounds)

        for (freedom in arrayOf(TAG_DIRECT, TAG_BYPASS)) outbounds.add(Outbound().apply {
            tag = freedom
            type = "direct"
        })
        outbounds.add(Outbound().apply {
            tag = TAG_BLOCK
            type = "block"
        })

        // Bypass Lookup for the first profile
        bypassDNSBeans.forEach {
            var serverAddr = it.serverAddress

            if (it is ConfigBean) {
                var config = mutableMapOf<String, Any>()
                config = gson.fromJson(it.config, config.javaClass)
                config["server"]?.apply {
                    serverAddr = toString()
                }
            }

            if (!serverAddr.isIpAddress()) {
                domainListDNSDirectForce.add("full:${serverAddr}")
            }
        }

        remoteDns.forEach {
            var address = it
            if (address.contains("://")) {
                address = address.substringAfter("://")
            }
            "https://$address".toHttpUrlOrNull()?.apply {
                if (!host.isIpAddress()) {
                    domainListDNSDirectForce.add("full:$host")
                }
            }
        }

        dns.servers.add(DNSServerOptions().apply {
            address = "rcode://success"
            tag = "dns-block"
        })

        dns.servers.add(DNSServerOptions().apply {
            address = "local"
            tag = "dns-local"
            detour = TAG_DIRECT
        })

        directDNS.firstOrNull().let {
            dns.servers.add(DNSServerOptions().apply {
                val resolvedDirectDns = it ?: throw Exception("No direct DNS, check your settings!")
                address = resolvedDirectDns
                tag = "dns-direct"
                detour = TAG_DIRECT
                if (resolvedDirectDns != RuProtectionPolicy.LOCAL_DNS_ADDRESS) {
                    address_resolver = "dns-local"
                }
                strategy = autoDnsDomainStrategy(SingBoxOptionsUtil.domainStrategy(tag))
            })
        }

        remoteDns.firstOrNull().let {
            // Always use direct DNS for urlTest
            if (!forTest) dns.servers.add(DNSServerOptions().apply {
                val resolvedRemoteDns = it ?: throw Exception("No remote DNS, check your settings!")
                address = resolvedRemoteDns
                tag = "dns-remote"
                if (RuProtectionPolicy.shouldDetourRemoteDnsThroughProxy(forTest, isStandaloneByeDpi)) {
                    detour = TAG_PROXY
                }
                if (RuProtectionPolicy.needsAddressResolver(resolvedRemoteDns)) {
                    address_resolver = "dns-direct"
                }
                strategy = autoDnsDomainStrategy(SingBoxOptionsUtil.domainStrategy(tag))
            })
        }

        dns.final_ = if (forTest || isStandaloneByeDpi) "dns-direct" else "dns-remote"
        dns.strategy = RuProtectionPolicy.resolveDefaultDnsStrategy(
            ruProtectionActive = ruProtection,
            effectiveIpv6Mode = ipv6Mode,
            fallbackStrategy = autoDnsDomainStrategy(SingBoxOptionsUtil.domainStrategy(dns.final_)),
        )

        // dns object user rules
        if (enableDnsRouting && !isStandaloneByeDpi) {
            userDNSRuleList.forEach {
                if (!it.checkEmpty()) dns.rules.add(it)
            }
        }

        if (forTest) {
            dns.rules = listOf()
        } else {
            // built-in DNS rules
            if (RuProtectionPolicy.shouldCaptureAndBlockIpv6InTun(isVPN, ipv6Mode)) {
                route.rules.add(0, Rule_DefaultOptions().apply {
                    inbound = listOf("tun-in")
                    ip_version = 6
                    // Always use action = "reject" (instant TCP RST + ICMPv6 Unreachable) rather than
                    // TAG_BLOCK so Chrome/Cronet QUIC UDP IPv6 sockets never blackhole or stall fallback.
                    action = "reject"
                })
            }
            route.rules.add(0, Rule_DefaultOptions().apply {
                protocol = listOf("dns")
                action = "hijack-dns"
            })
            route.rules.add(0, Rule_DefaultOptions().apply {
                port = listOf(53)
                action = "hijack-dns"
            })
            if (DataStore.bypassLanInCore || ruProtection) {
                route.rules.add(Rule_DefaultOptions().apply {
                    outbound = TAG_BYPASS
                    ip_is_private = true
                })
            }
            // block mcast (via TAG_BLOCK when monitoring/protection is active so tracker logs process & probe)
            route.rules.add(Rule_DefaultOptions().apply {
                ip_cidr = listOf("224.0.0.0/3", "ff00::/8")
                source_ip_cidr = listOf("224.0.0.0/3", "ff00::/8")
                if (ruProtection || DataStore.appMonitorEnabled) {
                    outbound = TAG_BLOCK
                } else {
                    action = "reject"
                }
            })
            // FakeDNS obj
            if (useFakeDns) {
                dns.fakeip = DNSFakeIPOptions().apply {
                    enabled = true
                    inet4_range = "198.18.0.0/15"
                    inet6_range = "fc00::/18"
                }
                dns.servers.add(DNSServerOptions().apply {
                    address = "fakeip"
                    tag = "dns-fake"
                    strategy = "ipv4_only"
                })
                dns.rules.add(DNSRule_DefaultOptions().apply {
                    inbound = listOf("tun-in")
                    server = "dns-fake"
                    disable_cache = true
                })
            }
            // avoid loopback
            dns.rules.add(0, DNSRule_DefaultOptions().apply {
                outbound = mutableListOf("any")
                server = "dns-direct"
            })
            // force bypass (always top DNS rule)
            if (domainListDNSDirectForce.isNotEmpty()) {
                dns.rules.add(0, DNSRule_DefaultOptions().apply {
                    makeSingBoxRule(domainListDNSDirectForce.toHashSet().toList())
                    server = "dns-direct"
                })
            }
            // Avoid loopback DNS resolution inside ciadpi (which would hit netd/FakeDNS when TUN is active).
        }

        if (isStandaloneByeDpi) {
            val insertAt = if (forTest) 0 else minOf(2, route.rules.size)
            route.rules.add(insertAt, Rule_DefaultOptions().apply {
                _hack_config_map["action"] = "resolve"
                _hack_config_map["server"] = "dns-direct"
                _hack_config_map["strategy"] = genDomainStrategy(true).ifEmpty { "prefer_ipv4" }
            })
        }

        if (!forTest) _hack_custom_config = DataStore.globalCustomConfig
    }.let {
        val configMap = it.asMap()
        Util.mergeJSON(configMap, proxy.requireBean().customConfigJson)
        ConfigBuildResult(
            gson.toJson(configMap),
            externalIndexMap,
            proxy.id,
            trafficMap,
            tagMap,
            if (buildSelector) group.id else -1L,
            byeDpiServices.values.toList(),
        )
    }

}
