package io.nekohasekai.sagernet.ui

import android.content.Context
import io.nekohasekai.sagernet.Key
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.database.DataStore

/**
 * Structured reference explaining every non-trivial TunXBox setting:
 * what it does technically, why the user might change it, and the Russia recommendation.
 */
object SettingsHelpCatalog {

    data class Entry(
        val key: String,
        val categoryRes: Int,
        val titleRes: Int,
        val whatRes: Int,
        val whyRes: Int,
        val recommendationRes: Int,
    )

    val entries: List<Entry> = listOf(
        // Routing & RU Protection
        Entry(
            key = Key.RU_PROTECTION,
            categoryRes = R.string.help_cat_route,
            titleRes = R.string.ru_protection_title,
            whatRes = R.string.help_ru_prot_what,
            whyRes = R.string.help_ru_prot_why,
            recommendationRes = R.string.help_ru_prot_ru,
        ),
        Entry(
            key = Key.GLOBAL_EXIT_PROXY_ENABLED,
            categoryRes = R.string.help_cat_route,
            titleRes = R.string.global_exit_vps_title,
            whatRes = R.string.help_exit_vps_what,
            whyRes = R.string.help_exit_vps_why,
            recommendationRes = R.string.help_exit_vps_ru,
        ),
        Entry(
            key = "globalExitProxySelect",
            categoryRes = R.string.help_cat_route,
            titleRes = R.string.global_exit_vps_select_title,
            whatRes = R.string.help_exit_vps_what,
            whyRes = R.string.help_exit_vps_why,
            recommendationRes = R.string.help_exit_vps_ru,
        ),
        Entry(
            key = Key.APP_MONITOR_ENABLED,
            categoryRes = R.string.help_cat_route,
            titleRes = R.string.app_monitor_title,
            whatRes = R.string.help_app_monitor_what,
            whyRes = R.string.help_app_monitor_why,
            recommendationRes = R.string.help_app_monitor_ru,
        ),
        Entry(
            key = Key.APP_MONITOR_AUTO_EXCLUDE_RU,
            categoryRes = R.string.help_cat_route,
            titleRes = R.string.app_monitor_auto_promote_switch,
            whatRes = R.string.help_app_monitor_what,
            whyRes = R.string.help_app_monitor_why,
            recommendationRes = R.string.help_app_monitor_ru,
        ),
        Entry(
            key = Key.PROXY_APPS,
            categoryRes = R.string.help_cat_route,
            titleRes = R.string.proxied_apps,
            whatRes = R.string.help_proxy_apps_what,
            whyRes = R.string.help_proxy_apps_why,
            recommendationRes = R.string.help_proxy_apps_ru,
        ),
        Entry(
            key = Key.BYPASS_LAN,
            categoryRes = R.string.help_cat_route,
            titleRes = R.string.route_opt_bypass_lan,
            whatRes = R.string.help_bypass_lan_what,
            whyRes = R.string.help_bypass_lan_why,
            recommendationRes = R.string.help_bypass_lan_ru,
        ),
        Entry(
            key = Key.BYPASS_LAN_IN_CORE,
            categoryRes = R.string.help_cat_route,
            titleRes = R.string.bypass_lan_in_core,
            whatRes = R.string.help_bypass_lan_core_what,
            whyRes = R.string.help_bypass_lan_core_why,
            recommendationRes = R.string.help_bypass_lan_core_ru,
        ),
        Entry(
            key = Key.TRAFFIC_SNIFFING,
            categoryRes = R.string.help_cat_route,
            titleRes = R.string.traffic_sniffing,
            whatRes = R.string.help_sniffing_what,
            whyRes = R.string.help_sniffing_why,
            recommendationRes = R.string.help_sniffing_ru,
        ),
        Entry(
            key = Key.RESOLVE_DESTINATION,
            categoryRes = R.string.help_cat_route,
            titleRes = R.string.resolve_destination,
            whatRes = R.string.help_resolve_dest_what,
            whyRes = R.string.help_resolve_dest_why,
            recommendationRes = R.string.help_resolve_dest_ru,
        ),
        Entry(
            key = Key.IPV6_MODE,
            categoryRes = R.string.help_cat_route,
            titleRes = R.string.ipv6,
            whatRes = R.string.help_ipv6_what,
            whyRes = R.string.help_ipv6_why,
            recommendationRes = R.string.help_ipv6_ru,
        ),
        Entry(
            key = Key.RULES_PROVIDER,
            categoryRes = R.string.help_cat_route,
            titleRes = R.string.route_rules_provider,
            whatRes = R.string.help_rules_provider_what,
            whyRes = R.string.help_rules_provider_why,
            recommendationRes = R.string.help_rules_provider_ru,
        ),

        // DNS
        Entry(
            key = Key.REMOTE_DNS,
            categoryRes = R.string.help_cat_dns,
            titleRes = R.string.remote_dns,
            whatRes = R.string.help_remote_dns_what,
            whyRes = R.string.help_remote_dns_why,
            recommendationRes = R.string.help_remote_dns_ru,
        ),
        Entry(
            key = Key.DIRECT_DNS,
            categoryRes = R.string.help_cat_dns,
            titleRes = R.string.direct_dns,
            whatRes = R.string.help_direct_dns_what,
            whyRes = R.string.help_direct_dns_why,
            recommendationRes = R.string.help_direct_dns_ru,
        ),
        Entry(
            key = Key.ENABLE_DNS_ROUTING,
            categoryRes = R.string.help_cat_dns,
            titleRes = R.string.enable_dns_routing,
            whatRes = R.string.help_dns_routing_what,
            whyRes = R.string.help_dns_routing_why,
            recommendationRes = R.string.help_dns_routing_ru,
        ),
        Entry(
            key = Key.ENABLE_FAKEDNS,
            categoryRes = R.string.help_cat_dns,
            titleRes = R.string.enable_fakedns,
            whatRes = R.string.help_fakedns_what,
            whyRes = R.string.help_fakedns_why,
            recommendationRes = R.string.help_fakedns_ru,
        ),
        Entry(
            key = "domain_strategy_for_remote",
            categoryRes = R.string.help_cat_dns,
            titleRes = R.string.domain_strategy_for_remote,
            whatRes = R.string.help_dns_strategy_what,
            whyRes = R.string.help_dns_strategy_why,
            recommendationRes = R.string.help_dns_strategy_ru,
        ),
        Entry(
            key = "domain_strategy_for_direct",
            categoryRes = R.string.help_cat_dns,
            titleRes = R.string.domain_strategy_for_direct,
            whatRes = R.string.help_dns_strategy_what,
            whyRes = R.string.help_dns_strategy_why,
            recommendationRes = R.string.help_dns_strategy_ru,
        ),
        Entry(
            key = "domain_strategy_for_server",
            categoryRes = R.string.help_cat_dns,
            titleRes = R.string.domain_strategy_for_server,
            whatRes = R.string.help_dns_strategy_what,
            whyRes = R.string.help_dns_strategy_why,
            recommendationRes = R.string.help_dns_strategy_ru,
        ),

        // General & Engine
        Entry(
            key = Key.SERVICE_MODE,
            categoryRes = R.string.help_cat_general,
            titleRes = R.string.service_mode,
            whatRes = R.string.help_servicemode_what,
            whyRes = R.string.help_servicemode_why,
            recommendationRes = R.string.help_servicemode_ru,
        ),
        Entry(
            key = Key.TUN_IMPLEMENTATION,
            categoryRes = R.string.help_cat_general,
            titleRes = R.string.tun_implementation,
            whatRes = R.string.help_tun_what,
            whyRes = R.string.help_tun_why,
            recommendationRes = R.string.help_tun_ru,
        ),
        Entry(
            key = Key.MTU,
            categoryRes = R.string.help_cat_general,
            titleRes = R.string.mtu,
            whatRes = R.string.help_mtu_what,
            whyRes = R.string.help_mtu_why,
            recommendationRes = R.string.help_mtu_ru,
        ),
        Entry(
            key = Key.PERSIST_ACROSS_REBOOT,
            categoryRes = R.string.help_cat_general,
            titleRes = R.string.auto_connect,
            whatRes = R.string.help_autoconnect_what,
            whyRes = R.string.help_autoconnect_why,
            recommendationRes = R.string.help_autoconnect_ru,
        ),
        Entry(
            key = Key.SPEED_INTERVAL,
            categoryRes = R.string.help_cat_general,
            titleRes = R.string.speed_interval,
            whatRes = R.string.help_speed_stats_what,
            whyRes = R.string.help_speed_stats_why,
            recommendationRes = R.string.help_speed_stats_ru,
        ),
        Entry(
            key = Key.PROFILE_TRAFFIC_STATISTICS,
            categoryRes = R.string.help_cat_general,
            titleRes = R.string.profile_traffic_statistics,
            whatRes = R.string.help_speed_stats_what,
            whyRes = R.string.help_speed_stats_why,
            recommendationRes = R.string.help_speed_stats_ru,
        ),
        Entry(
            key = Key.ACQUIRE_WAKE_LOCK,
            categoryRes = R.string.help_cat_general,
            titleRes = R.string.acquire_wake_lock,
            whatRes = R.string.help_wakelock_what,
            whyRes = R.string.help_wakelock_why,
            recommendationRes = R.string.help_wakelock_ru,
        ),
        Entry(
            key = Key.METERED_NETWORK,
            categoryRes = R.string.help_cat_general,
            titleRes = R.string.metered,
            whatRes = R.string.help_metered_what,
            whyRes = R.string.help_metered_why,
            recommendationRes = R.string.help_metered_ru,
        ),

        // Inbound & LAN
        Entry(
            key = Key.MIXED_PORT,
            categoryRes = R.string.help_cat_inbound,
            titleRes = R.string.port_proxy,
            whatRes = R.string.help_mixed_port_what,
            whyRes = R.string.help_mixed_port_why,
            recommendationRes = R.string.help_mixed_port_ru,
        ),
        Entry(
            key = Key.APPEND_HTTP_PROXY,
            categoryRes = R.string.help_cat_inbound,
            titleRes = R.string.append_http_proxy,
            whatRes = R.string.help_append_http_what,
            whyRes = R.string.help_append_http_why,
            recommendationRes = R.string.help_append_http_ru,
        ),
        Entry(
            key = Key.ALLOW_ACCESS,
            categoryRes = R.string.help_cat_inbound,
            titleRes = R.string.allow_access,
            whatRes = R.string.help_allow_access_what,
            whyRes = R.string.help_allow_access_why,
            recommendationRes = R.string.help_allow_access_ru,
        ),

        // Reliability, Security & Diagnostics
        Entry(
            key = Key.CONNECTION_TEST_URL,
            categoryRes = R.string.help_cat_reliability,
            titleRes = R.string.connection_test_url,
            whatRes = R.string.help_test_url_what,
            whyRes = R.string.help_test_url_why,
            recommendationRes = R.string.help_test_url_ru,
        ),
        Entry(
            key = Key.ENABLE_CLASH_API,
            categoryRes = R.string.help_cat_reliability,
            titleRes = R.string.enable_clash_api,
            whatRes = R.string.help_clash_api_what,
            whyRes = R.string.help_clash_api_why,
            recommendationRes = R.string.help_clash_api_ru,
        ),
        Entry(
            key = Key.NETWORK_CHANGE_RESET_CONNECTIONS,
            categoryRes = R.string.help_cat_reliability,
            titleRes = R.string.network_change_reset_connections,
            whatRes = R.string.help_net_reset_what,
            whyRes = R.string.help_net_reset_why,
            recommendationRes = R.string.help_net_reset_ru,
        ),
        Entry(
            key = Key.WAKE_RESET_CONNECTIONS,
            categoryRes = R.string.help_cat_reliability,
            titleRes = R.string.wake_reset_connections,
            whatRes = R.string.help_wake_reset_what,
            whyRes = R.string.help_wake_reset_why,
            recommendationRes = R.string.help_wake_reset_ru,
        ),
        Entry(
            key = Key.GLOBAL_ALLOW_INSECURE,
            categoryRes = R.string.help_cat_reliability,
            titleRes = R.string.global_allow_insecure,
            whatRes = R.string.help_allow_insecure_what,
            whyRes = R.string.help_allow_insecure_why,
            recommendationRes = R.string.help_allow_insecure_ru,
        ),
        Entry(
            key = Key.ALLOW_INSECURE_ON_REQUEST,
            categoryRes = R.string.help_cat_reliability,
            titleRes = R.string.allow_insecure_on_request_sum,
            whatRes = R.string.help_allow_insecure_what,
            whyRes = R.string.help_allow_insecure_why,
            recommendationRes = R.string.help_allow_insecure_ru,
        ),
        Entry(
            key = Key.APP_TLS_VERSION,
            categoryRes = R.string.help_cat_reliability,
            titleRes = R.string.app_tls_version,
            whatRes = R.string.help_tls_ver_what,
            whyRes = R.string.help_tls_ver_why,
            recommendationRes = R.string.help_tls_ver_ru,
        ),
        Entry(
            key = Key.LOG_LEVEL,
            categoryRes = R.string.help_cat_reliability,
            titleRes = R.string.log_level,
            whatRes = R.string.help_log_level_what,
            whyRes = R.string.help_log_level_why,
            recommendationRes = R.string.help_log_level_ru,
        ),
    )

    private val byKey: Map<String, Entry> = entries.associateBy { it.key }

    fun findByKey(key: String?): Entry? = key?.let { byKey[it] }

    fun currentValueLabel(context: Context, key: String): String {
        val on = context.getString(R.string.wizard_state_on)
        val off = context.getString(R.string.wizard_state_off)
        return when (key) {
            Key.RU_PROTECTION -> if (DataStore.ruProtection) on else off
            Key.GLOBAL_EXIT_PROXY_ENABLED, "globalExitProxySelect" ->
                RuExitAndMonitorUiHelper.formatExitVpsSummary(context)
            Key.APP_MONITOR_ENABLED -> if (DataStore.appMonitorEnabled) on else off
            Key.APP_MONITOR_AUTO_EXCLUDE_RU -> if (DataStore.appMonitorAutoExcludeRu) on else off
            Key.PROXY_APPS -> if (DataStore.proxyApps) on else off
            Key.BYPASS_LAN -> if (DataStore.bypassLan) on else off
            Key.BYPASS_LAN_IN_CORE -> if (DataStore.bypassLanInCore) on else off
            Key.TRAFFIC_SNIFFING -> DataStore.trafficSniffing.toString()
            Key.RESOLVE_DESTINATION -> if (DataStore.resolveDestination) on else off
            Key.IPV6_MODE -> DataStore.ipv6Mode.toString()
            Key.RULES_PROVIDER -> DataStore.rulesProvider.toString()
            Key.REMOTE_DNS -> DataStore.remoteDns
            Key.DIRECT_DNS -> DataStore.directDns
            Key.ENABLE_DNS_ROUTING -> if (DataStore.enableDnsRouting) on else off
            Key.ENABLE_FAKEDNS -> if (DataStore.enableFakeDns) on else off
            Key.SERVICE_MODE -> DataStore.serviceMode
            Key.TUN_IMPLEMENTATION -> when (DataStore.tunImplementation) {
                0 -> "gVisor"
                1 -> "System"
                else -> "Mixed"
            }
            Key.MTU -> DataStore.mtu.toString()
            Key.PERSIST_ACROSS_REBOOT -> if (DataStore.persistAcrossReboot) on else off
            Key.SPEED_INTERVAL -> "${DataStore.speedInterval} ms"
            Key.PROFILE_TRAFFIC_STATISTICS -> if (DataStore.profileTrafficStatistics) on else off
            Key.ACQUIRE_WAKE_LOCK -> if (DataStore.acquireWakeLock) on else off
            Key.METERED_NETWORK -> if (DataStore.meteredNetwork) on else off
            Key.MIXED_PORT -> DataStore.mixedPort.toString()
            Key.APPEND_HTTP_PROXY -> if (DataStore.appendHttpProxy) on else off
            Key.ALLOW_ACCESS -> if (DataStore.allowAccess) on else off
            Key.CONNECTION_TEST_URL -> DataStore.connectionTestURL
            Key.ENABLE_CLASH_API -> if (DataStore.enableClashAPI) on else off
            Key.NETWORK_CHANGE_RESET_CONNECTIONS -> if (DataStore.networkChangeResetConnections) on else off
            Key.WAKE_RESET_CONNECTIONS -> if (DataStore.wakeResetConnections) on else off
            Key.GLOBAL_ALLOW_INSECURE -> if (DataStore.globalAllowInsecure) on else off
            Key.ALLOW_INSECURE_ON_REQUEST -> if (DataStore.allowInsecureOnRequest) on else off
            Key.APP_TLS_VERSION -> DataStore.appTLSVersion.ifBlank { "1.2" }
            Key.LOG_LEVEL -> when (DataStore.logLevel) {
                0 -> "none"
                1 -> "warn"
                2 -> "info"
                3 -> "debug"
                else -> "trace"
            }
            else -> ""
        }
    }

    fun formatEntryCard(context: Context, entry: Entry): String = buildString {
        val currentVal = currentValueLabel(context, entry.key)
        if (currentVal.isNotBlank()) {
            append(context.getString(R.string.help_current_val, currentVal)).append("\n\n")
        }
        append("▸ ").append(context.getString(R.string.help_sec_how)).append("\n")
        append(context.getString(entry.whatRes)).append("\n\n")
        append("▸ ").append(context.getString(R.string.help_sec_why)).append("\n")
        append(context.getString(entry.whyRes)).append("\n\n")
        append("▸ ").append(context.getString(R.string.help_sec_ru)).append("\n")
        append(context.getString(entry.recommendationRes))
    }

    fun formatFullReference(context: Context): String = buildString {
        var lastCat = -1
        for (entry in entries) {
            if (entry.categoryRes != lastCat) {
                if (lastCat != -1) append("\n\n")
                append("=== ").append(context.getString(entry.categoryRes)).append(" ===\n")
                lastCat = entry.categoryRes
            }
            append("\n• ").append(context.getString(entry.titleRes))
            val cur = currentValueLabel(context, entry.key)
            if (cur.isNotBlank()) append(" [").append(cur).append("]")
            append("\n")
            append("  ").append(context.getString(R.string.help_sec_how)).append(": ")
            append(context.getString(entry.whatRes)).append("\n")
            append("  ").append(context.getString(R.string.help_sec_why)).append(": ")
            append(context.getString(entry.whyRes)).append("\n")
            append("  ").append(context.getString(R.string.help_sec_ru)).append(": ")
            append(context.getString(entry.recommendationRes)).append("\n")
        }
    }
}
