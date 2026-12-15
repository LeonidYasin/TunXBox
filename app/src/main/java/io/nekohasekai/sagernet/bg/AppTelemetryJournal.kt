package io.nekohasekai.sagernet.bg

import android.content.Context
import io.nekohasekai.sagernet.BuildConfig
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.ktx.Logs
import io.nekohasekai.sagernet.ktx.app
import io.nekohasekai.sagernet.utils.PackageCache
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Persistent collector & journal for real per-app connection telemetry captured from sing-box
 * diagTracker (`Libcore.getRuntimeSnapshotJSON`). Strictly event-based — never fabricates data.
 */
object AppTelemetryJournal {

    private const val FILE_NAME = "app_telemetry_v1.json"
    private const val MAX_EVENTS = 600
    private const val MAX_HOSTS_PER_APP = 30
    private const val MAX_SEEN_IDS = 4000

    data class AppSummary(
        val packageName: String,
        val appLabel: String,
        val totalConnections: Int,
        val blockedCount: Int,
        val directRuCount: Int,
        val tunnelCount: Int,
        val stunCount: Int,
        val dohCount: Int,
        val multicastLanCount: Int,
        val ipCheckCount: Int,
        val ruTelemetryCount: Int,
        val firstSeenMs: Long,
        val lastSeenMs: Long,
        val recentHosts: List<String>,
        val autoPromotedRu: Boolean,
        val protectedGlobal: Boolean,
        val currentlyExcluded: Boolean,
    )

    data class EventEntry(
        val timestampMs: Long,
        val packageName: String,
        val appLabel: String,
        val network: String,
        val protocol: String,
        val destHost: String,
        val destPort: Int,
        val outbound: String,
        val category: AppTelemetryPolicy.ProbeCategory,
        val actionTaken: AppTelemetryPolicy.ActionTaken,
    )

    data class InstalledRuApp(
        val packageName: String,
        val appLabel: String,
        val source: String,
        val excluded: Boolean,
        val manualInclude: Boolean,
        val totalConnections: Int,
        val recentHosts: List<String>,
    )

    data class Snapshot(
        val apps: List<AppSummary>,
        val events: List<EventEntry>,
        val installedRuApps: List<InstalledRuApp> = emptyList(),
    )

    private val lock = Any()
    private val seenConnIds = LinkedHashSet<Long>()
    private var lastSessionMarker: Long = -1L

    fun resetSessionTracking() {
        synchronized(lock) {
            seenConnIds.clear()
            lastSessionMarker = -1L
        }
    }

    private fun storeFile(context: Context = app): File = File(context.filesDir, FILE_NAME)

    private fun loadRawLocked(context: Context): JSONObject {
        val f = storeFile(context)
        if (!f.exists()) return JSONObject()
        return runCatching { JSONObject(f.readText()) }.getOrElse { JSONObject() }
    }

    private fun saveRawLocked(context: Context, root: JSONObject) {
        val f = storeFile(context)
        val tmp = File(context.filesDir, "$FILE_NAME.tmp")
        tmp.writeText(root.toString())
        if (!tmp.renameTo(f)) {
            f.writeText(root.toString())
            tmp.delete()
        }
    }

    fun clear(context: Context = app) {
        synchronized(lock) {
            seenConnIds.clear()
            storeFile(context).delete()
        }
    }

    /**
     * Ingests `Libcore.getRuntimeSnapshotJSON` JSON payload from `:bg`, deduplicates connection IDs,
     * classifies events, persists per-app stats + recent ring events, and auto-promotes qualifying
     * RU/antifraud apps when `DataStore.appMonitorAutoExcludeRu` is enabled.
     *
     * @return list of newly auto-promoted package names (if any).
     */
    fun ingestCoreSnapshot(
        coreJsonRaw: String,
        sessionMarker: Long,
        context: Context = app,
    ): List<String> {
        if (coreJsonRaw.isBlank()) return emptyList()
        val core = runCatching { JSONObject(coreJsonRaw) }.getOrNull() ?: return emptyList()
        if (!core.optBoolean("running", false)) return emptyList()

        val samples = mutableListOf<AppTelemetryPolicy.RawConnSample>()
        fun collectArray(arr: JSONArray?) {
            if (arr == null) return
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val id = obj.optLong("id", -1L)
                if (id <= 0L) continue
                samples.add(
                    AppTelemetryPolicy.RawConnSample(
                        id = id,
                        network = obj.optString("network", ""),
                        outbound = obj.optString("outbound", ""),
                        rule = obj.optString("rule", ""),
                        destHost = obj.optString("destHost", ""),
                        destPort = obj.optInt("destPort", 0),
                        protocol = obj.optString("protocol", ""),
                        process = obj.optString("process", ""),
                        uploadBytes = obj.optLong("uploadBytes", 0L),
                        downloadBytes = obj.optLong("downloadBytes", 0L),
                        startedMs = obj.optLong("startedMs", System.currentTimeMillis()),
                    )
                )
            }
        }
        collectArray(core.optJSONArray("active"))
        collectArray(core.optJSONArray("recentClosed"))

        if (samples.isEmpty()) return emptyList()

        PackageCache.awaitLoadSync()
        val newlyPromoted = mutableListOf<String>()

        synchronized(lock) {
            if (lastSessionMarker != sessionMarker) {
                seenConnIds.clear()
                lastSessionMarker = sessionMarker
            }

            val freshEvents = mutableListOf<AppTelemetryPolicy.ClassifiedEvent>()
            for (sample in samples.sortedBy { it.id }) {
                if (sample.id in seenConnIds) continue
                seenConnIds.add(sample.id)
                if (seenConnIds.size > MAX_SEEN_IDS) {
                    val it = seenConnIds.iterator()
                    if (it.hasNext()) {
                        it.next()
                        it.remove()
                    }
                }
                freshEvents.add(AppTelemetryPolicy.classify(sample))
            }

            if (freshEvents.isEmpty()) return emptyList()

            val root = loadRawLocked(context)
            val appsMap = root.optJSONObject("apps") ?: JSONObject()
            val eventsArr = root.optJSONArray("events") ?: JSONArray()

            val staticCatalog = RuProtectionManager.staticCatalogPackages(context)
            val manualInclude = RuProtectionPolicy.parsePackageList(DataStore.ruProtectionManualInclude)
            val alreadyPromoted = RuProtectionManager.telemetryPromotedPackages().toMutableSet()

            for (ev in freshEvents) {
                val appObj = appsMap.optJSONObject(ev.packageName) ?: JSONObject().apply {
                    put("packageName", ev.packageName)
                    put("firstSeenMs", ev.timestampMs)
                }
                val label = resolveAppLabel(ev.packageName)
                appObj.put("appLabel", label)
                appObj.put("total", appObj.optInt("total", 0) + 1)
                appObj.put("lastSeenMs", maxOf(appObj.optLong("lastSeenMs", 0L), ev.timestampMs))

                when (ev.actionTaken) {
                    AppTelemetryPolicy.ActionTaken.BLOCKED ->
                        appObj.put("blocked", appObj.optInt("blocked", 0) + 1)
                    AppTelemetryPolicy.ActionTaken.DIRECT_RU ->
                        appObj.put("directRu", appObj.optInt("directRu", 0) + 1)
                    AppTelemetryPolicy.ActionTaken.TUNNELED ->
                        appObj.put("tunneled", appObj.optInt("tunneled", 0) + 1)
                }

                when (ev.category) {
                    AppTelemetryPolicy.ProbeCategory.STUN_IP_PROBE ->
                        appObj.put("stun", appObj.optInt("stun", 0) + 1)
                    AppTelemetryPolicy.ProbeCategory.DOH_BYPASS ->
                        appObj.put("doh", appObj.optInt("doh", 0) + 1)
                    AppTelemetryPolicy.ProbeCategory.MULTICAST_LAN_SCAN ->
                        appObj.put("multicastLan", appObj.optInt("multicastLan", 0) + 1)
                    AppTelemetryPolicy.ProbeCategory.IP_CHECKER ->
                        appObj.put("ipCheck", appObj.optInt("ipCheck", 0) + 1)
                    AppTelemetryPolicy.ProbeCategory.RU_TELEMETRY_ANTIFRAUD ->
                        appObj.put("ruTelemetry", appObj.optInt("ruTelemetry", 0) + 1)
                    AppTelemetryPolicy.ProbeCategory.RU_DIRECT_HOST,
                    AppTelemetryPolicy.ProbeCategory.TUNNEL_GENERAL -> Unit
                }

                val ruSignalInc = if (AppTelemetryPolicy.isRuOrMonitorSignal(ev.category)) 1 else 0
                if (ruSignalInc > 0) {
                    appObj.put("ruSignals", appObj.optInt("ruSignals", 0) + 1)
                }

                val hostEntry = if (ev.destPort > 0) "${ev.destHost}:${ev.destPort}" else ev.destHost
                if (hostEntry.isNotBlank()) {
                    val prevHosts = appObj.optJSONArray("hosts") ?: JSONArray()
                    val nextHosts = JSONArray()
                    nextHosts.put(hostEntry)
                    for (j in 0 until prevHosts.length()) {
                        val h = prevHosts.optString(j, "")
                        if (h.isNotBlank() && h != hostEntry && nextHosts.length() < MAX_HOSTS_PER_APP) {
                            nextHosts.put(h)
                        }
                    }
                    appObj.put("hosts", nextHosts)
                }

                appsMap.put(ev.packageName, appObj)

                val eventObj = JSONObject()
                    .put("timestampMs", ev.timestampMs)
                    .put("packageName", ev.packageName)
                    .put("appLabel", label)
                    .put("network", ev.network)
                    .put("protocol", ev.protocol)
                    .put("destHost", ev.destHost)
                    .put("destPort", ev.destPort)
                    .put("outbound", ev.outbound)
                    .put("category", ev.category.name)
                    .put("actionTaken", ev.actionTaken.name)
                eventsArr.put(eventObj)

                val total = appObj.optInt("total", 0)
                val ruSignals = appObj.optInt("ruSignals", 0)
                val blocked = appObj.optInt("blocked", 0)
                if (DataStore.ruProtection &&
                    DataStore.bypass &&
                    DataStore.appMonitorAutoExcludeRu &&
                    AppTelemetryPolicy.shouldSuggestOrPromoteRuExclusion(
                        counts = AppTelemetryPolicy.AppCounts(
                            packageName = ev.packageName,
                            totalEvents = total,
                            ruOrProbeEvents = ruSignals,
                            blockedEvents = blocked,
                        ),
                        staticCatalog = staticCatalog,
                        manualInclude = manualInclude,
                        alreadyPromoted = alreadyPromoted,
                        selfPackageName = BuildConfig.APPLICATION_ID,
                    )
                ) {
                    if (ev.packageName !in alreadyPromoted) {
                        alreadyPromoted.add(ev.packageName)
                        newlyPromoted.add(ev.packageName)
                    }
                }
            }

            // Trim event array to newest MAX_EVENTS
            val trimmedEvents = if (eventsArr.length() > MAX_EVENTS) {
                val start = eventsArr.length() - MAX_EVENTS
                JSONArray().apply {
                    for (i in start until eventsArr.length()) {
                        put(eventsArr.getJSONObject(i))
                    }
                }
            } else {
                eventsArr
            }

            root.put("apps", appsMap)
            root.put("events", trimmedEvents)
            saveRawLocked(context, root)
        }

        if (newlyPromoted.isNotEmpty()) {
            newlyPromoted.forEach { pkg ->
                RuProtectionManager.promoteTelemetryPackage(pkg, context = context, reloadIfRunning = false)
            }
            Logs.i("AppTelemetry auto-promoted RU packages: ${newlyPromoted.joinToString(", ")}")
        }
        return newlyPromoted
    }

    fun readSnapshot(context: Context = app): Snapshot {
        PackageCache.awaitLoadSync()
        val staticCatalog = RuProtectionManager.staticCatalogPackages(context)
        val promotedSet = RuProtectionManager.telemetryPromotedPackages()
        val manualIncludeSet = RuProtectionPolicy.parsePackageList(DataStore.ruProtectionManualInclude)
        val excludedSet = RuProtectionPolicy.parsePackageList(DataStore.individual)
        val proxyApps = DataStore.proxyApps
        val bypass = DataStore.bypass
        val ruProtectionOn = DataStore.ruProtection
        PackageCache.awaitLoadSync()
        val installedKeys = PackageCache.safeInstalledPackageKeys()
        val activeRuExclusions = if (ruProtectionOn) {
            RuProtectionManager.activeExclusions(installedKeys, context)
        } else {
            emptySet()
        }

        val root = synchronized(lock) { loadRawLocked(context) }
        val appsObj = root.optJSONObject("apps") ?: JSONObject()
        val eventsArr = root.optJSONArray("events") ?: JSONArray()

        val appList = mutableListOf<AppSummary>()
        val keys = appsObj.keys()
        while (keys.hasNext()) {
            val pkg = keys.next()
            val obj = appsObj.optJSONObject(pkg) ?: continue
            val hostsArr = obj.optJSONArray("hosts") ?: JSONArray()
            val hosts = (0 until hostsArr.length()).mapNotNull { hostsArr.optString(it).takeIf { s -> s.isNotBlank() } }
            appList.add(
                AppSummary(
                    packageName = pkg,
                    appLabel = obj.optString("appLabel", "").ifBlank { resolveAppLabel(pkg) },
                    totalConnections = obj.optInt("total", 0),
                    blockedCount = obj.optInt("blocked", 0),
                    directRuCount = obj.optInt("directRu", 0),
                    tunnelCount = obj.optInt("tunneled", 0),
                    stunCount = obj.optInt("stun", 0),
                    dohCount = obj.optInt("doh", 0),
                    multicastLanCount = obj.optInt("multicastLan", 0),
                    ipCheckCount = obj.optInt("ipCheck", 0),
                    ruTelemetryCount = obj.optInt("ruTelemetry", 0),
                    firstSeenMs = obj.optLong("firstSeenMs", 0L),
                    lastSeenMs = obj.optLong("lastSeenMs", 0L),
                    recentHosts = hosts,
                    autoPromotedRu = pkg in promotedSet,
                    protectedGlobal = AppTelemetryPolicy.isProtectedGlobalPackage(pkg, BuildConfig.APPLICATION_ID),
                    currentlyExcluded = RuProtectionPolicy.isAppExcludedFromVpn(
                        packageName = pkg,
                        proxyApps = proxyApps,
                        bypassMode = bypass,
                        individual = excludedSet,
                        ruProtectionEnabled = ruProtectionOn,
                        activeRuExclusions = activeRuExclusions,
                    ),
                )
            )
        }
        appList.sortWith(
            compareByDescending<AppSummary> { it.blockedCount + it.stunCount + it.dohCount + it.ipCheckCount + it.ruTelemetryCount }
                .thenByDescending { it.lastSeenMs }
        )

        val eventList = mutableListOf<EventEntry>()
        for (i in eventsArr.length() - 1 downTo 0) {
            val obj = eventsArr.optJSONObject(i) ?: continue
            val cat = runCatching { AppTelemetryPolicy.ProbeCategory.valueOf(obj.optString("category")) }
                .getOrDefault(AppTelemetryPolicy.ProbeCategory.TUNNEL_GENERAL)
            val act = runCatching { AppTelemetryPolicy.ActionTaken.valueOf(obj.optString("actionTaken")) }
                .getOrDefault(AppTelemetryPolicy.ActionTaken.TUNNELED)
            eventList.add(
                EventEntry(
                    timestampMs = obj.optLong("timestampMs", 0L),
                    packageName = obj.optString("packageName", "unknown"),
                    appLabel = obj.optString("appLabel", "unknown"),
                    network = obj.optString("network", ""),
                    protocol = obj.optString("protocol", ""),
                    destHost = obj.optString("destHost", ""),
                    destPort = obj.optInt("destPort", 0),
                    outbound = obj.optString("outbound", ""),
                    category = cat,
                    actionTaken = act,
                )
            )
        }
        val appSummaryByPkg = appList.associateBy { it.packageName }
        val installedRuApps = (staticCatalog + promotedSet)
            .asSequence()
            .filter { it in installedKeys && it != BuildConfig.APPLICATION_ID }
            .map { pkg ->
                val summary = appSummaryByPkg[pkg]
                val source = when {
                    pkg in staticCatalog && pkg in promotedSet -> "catalog+telemetry"
                    pkg in promotedSet -> "telemetry_promoted"
                    else -> "ru_catalog"
                }
                InstalledRuApp(
                    packageName = pkg,
                    appLabel = summary?.appLabel ?: resolveAppLabel(pkg),
                    source = source,
                    excluded = RuProtectionPolicy.isAppExcludedFromVpn(
                        packageName = pkg,
                        proxyApps = proxyApps,
                        bypassMode = bypass,
                        individual = excludedSet,
                        ruProtectionEnabled = ruProtectionOn,
                        activeRuExclusions = activeRuExclusions,
                    ),
                    manualInclude = pkg in manualIncludeSet || (!bypass && proxyApps && pkg in excludedSet),
                    totalConnections = summary?.totalConnections ?: 0,
                    recentHosts = summary?.recentHosts ?: emptyList(),
                )
            }
            .sortedWith(compareBy<InstalledRuApp> { it.appLabel.lowercase() }.thenBy { it.packageName })
            .toList()

        return Snapshot(apps = appList, events = eventList, installedRuApps = installedRuApps)
    }

    fun toJson(snapshot: Snapshot): JSONObject {
        val appsJson = JSONArray()
        snapshot.apps.forEach { a ->
            appsJson.put(
                JSONObject()
                    .put("packageName", a.packageName)
                    .put("appLabel", a.appLabel)
                    .put("totalConnections", a.totalConnections)
                    .put("blockedCount", a.blockedCount)
                    .put("directRuCount", a.directRuCount)
                    .put("tunnelCount", a.tunnelCount)
                    .put("stunCount", a.stunCount)
                    .put("dohCount", a.dohCount)
                    .put("multicastLanCount", a.multicastLanCount)
                    .put("ipCheckCount", a.ipCheckCount)
                    .put("ruTelemetryCount", a.ruTelemetryCount)
                    .put("firstSeenMs", a.firstSeenMs)
                    .put("lastSeenMs", a.lastSeenMs)
                    .put("recentHosts", JSONArray(a.recentHosts))
                    .put("autoPromotedRu", a.autoPromotedRu)
                    .put("protectedGlobal", a.protectedGlobal)
                    .put("currentlyExcluded", a.currentlyExcluded)
            )
        }
        val eventsJson = JSONArray()
        snapshot.events.take(200).forEach { e ->
            eventsJson.put(
                JSONObject()
                    .put("timestampMs", e.timestampMs)
                    .put("packageName", e.packageName)
                    .put("appLabel", e.appLabel)
                    .put("network", e.network)
                    .put("protocol", e.protocol)
                    .put("destHost", e.destHost)
                    .put("destPort", e.destPort)
                    .put("outbound", e.outbound)
                    .put("category", e.category.name)
                    .put("actionTaken", e.actionTaken.name)
            )
        }
        val installedRuJson = JSONArray()
        snapshot.installedRuApps.forEach { ru ->
            installedRuJson.put(
                JSONObject()
                    .put("packageName", ru.packageName)
                    .put("appLabel", ru.appLabel)
                    .put("source", ru.source)
                    .put("excluded", ru.excluded)
                    .put("manualInclude", ru.manualInclude)
                    .put("totalConnections", ru.totalConnections)
                    .put("recentHosts", JSONArray(ru.recentHosts))
            )
        }
        return JSONObject()
            .put("ruProtection", DataStore.ruProtection)
            .put("monitorEnabled", DataStore.appMonitorEnabled)
            .put("autoExcludeFromTelemetry", DataStore.appMonitorAutoExcludeRu)
            .put("appCount", snapshot.apps.size)
            .put("eventCount", snapshot.events.size)
            .put("installedRuCount", snapshot.installedRuApps.size)
            .put("apps", appsJson)
            .put("events", eventsJson)
            .put("installedRuApps", installedRuJson)
    }

    private fun resolveAppLabel(packageName: String): String {
        if (packageName.isBlank() || packageName == "unknown" || packageName.startsWith("uid:")) {
            return packageName.ifBlank { "unknown" }
        }
        return runCatching { PackageCache.loadLabel(packageName) }.getOrDefault(packageName)
    }
}
