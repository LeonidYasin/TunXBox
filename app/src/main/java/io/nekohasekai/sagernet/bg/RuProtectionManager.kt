package io.nekohasekai.sagernet.bg

import android.content.Context
import io.nekohasekai.sagernet.BuildConfig
import io.nekohasekai.sagernet.Key
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.ktx.Logs
import io.nekohasekai.sagernet.ktx.app
import io.nekohasekai.sagernet.utils.PackageCache
import moe.matsuri.nb4a.utils.NGUtil

object RuProtectionManager {

    private const val ASSET_RU_PACKAGES = "ru_packagename.txt"

    @Volatile
    private var cachedCatalog: Set<String>? = null

    fun staticCatalogPackages(context: Context = app): Set<String> {
        cachedCatalog?.let { return it }
        val loaded = runCatching {
            RuProtectionPolicy.parsePackageList(NGUtil.readTextFromAssets(context, ASSET_RU_PACKAGES))
        }.getOrElse { emptySet() }
        if (loaded.isNotEmpty()) {
            cachedCatalog = loaded
        }
        return loaded
    }

    fun telemetryPromotedPackages(): Set<String> {
        return RuProtectionPolicy.parsePackageList(DataStore.ruTelemetryAutoExcluded)
    }

    fun catalogPackages(context: Context = app): Set<String> {
        return staticCatalogPackages(context) + telemetryPromotedPackages()
    }

    @Synchronized
    fun syncFromPackageCache(
        installedPackages: Set<String>,
        notifyReload: Boolean = false,
        context: Context = app,
    ): Boolean {
        val catalog = catalogPackages(context)
        if (catalog.isEmpty()) return false

        val currentIndividual = RuProtectionPolicy.parsePackageList(DataStore.individual)
        val currentAutoExcluded = RuProtectionPolicy.parsePackageList(DataStore.ruProtectionAutoExcluded)
        val currentManualInclude = RuProtectionPolicy.parsePackageList(DataStore.ruProtectionManualInclude)

        val result = RuProtectionPolicy.computeSyncState(
            ruProtectionEnabled = DataStore.ruProtection,
            bypassMode = DataStore.bypass,
            currentProxyApps = DataStore.proxyApps,
            currentAutoProxyApps = DataStore.ruProtectionAutoProxyApps,
            currentIndividual = currentIndividual,
            currentAutoExcluded = currentAutoExcluded,
            currentManualInclude = currentManualInclude,
            catalogPackages = catalog,
            installedPackages = installedPackages,
            selfPackageName = BuildConfig.APPLICATION_ID,
        )

        if (!result.changed) return false

        val previousExcluded = currentAutoExcluded
        DataStore.individual = RuProtectionPolicy.serializePackageList(result.individual)
        DataStore.ruProtectionAutoExcluded = RuProtectionPolicy.serializePackageList(result.autoExcluded)
        DataStore.proxyApps = result.proxyApps
        DataStore.ruProtectionAutoProxyApps = result.autoProxyApps
        DataStore.bypass = result.bypassMode

        if (notifyReload && DataStore.serviceState.started && DataStore.serviceMode == Key.MODE_VPN) {
            val newlyExcluded = result.autoExcluded - previousExcluded
            if (newlyExcluded.isNotEmpty()) {
                Logs.i("RU Protection auto-excluded new apps: ${newlyExcluded.joinToString(", ")}")
                SagerNet.reloadService()
            }
        }
        return true
    }

    @Synchronized
    fun setEnabled(enabled: Boolean, context: Context = app, reloadIfRunning: Boolean = true): Int {
        DataStore.ruProtection = enabled
        PackageCache.awaitLoadSync()
        syncFromPackageCache(PackageCache.safeInstalledPackageKeys(), notifyReload = false, context = context)
        if (reloadIfRunning && DataStore.serviceState.started) {
            SagerNet.reloadService()
        }
        return activeExcludedCount()
    }

    @Synchronized
    fun promoteTelemetryPackage(
        packageName: String,
        context: Context = app,
        reloadIfRunning: Boolean = true,
    ): Boolean {
        if (packageName.isBlank() || packageName == BuildConfig.APPLICATION_ID) return false
        val promoted = telemetryPromotedPackages().toMutableSet()
        promoted.add(packageName)
        DataStore.ruTelemetryAutoExcluded = RuProtectionPolicy.serializePackageList(promoted)

        val manualInclude = RuProtectionPolicy.parsePackageList(DataStore.ruProtectionManualInclude) - packageName
        DataStore.ruProtectionManualInclude = RuProtectionPolicy.serializePackageList(manualInclude)

        PackageCache.awaitLoadSync()
        val changed = syncFromPackageCache(PackageCache.safeInstalledPackageKeys(), notifyReload = false, context = context)
        if (reloadIfRunning && DataStore.serviceState.started && DataStore.serviceMode == Key.MODE_VPN) {
            SagerNet.reloadService()
        }
        return changed
    }

    @Synchronized
    fun setAppExcludedManually(
        packageName: String,
        excluded: Boolean,
        context: Context = app,
        reloadIfRunning: Boolean = true,
    ) {
        if (packageName.isBlank() || packageName == BuildConfig.APPLICATION_ID) return
        val manualInclude = RuProtectionPolicy.parsePackageList(DataStore.ruProtectionManualInclude).toMutableSet()
        val promoted = telemetryPromotedPackages().toMutableSet()
        val individual = RuProtectionPolicy.parsePackageList(DataStore.individual).toMutableSet()
        val autoExcluded = RuProtectionPolicy.parsePackageList(DataStore.ruProtectionAutoExcluded).toMutableSet()
        val allowlistMode = DataStore.proxyApps && !DataStore.bypass

        if (allowlistMode) {
            // Preserve user's allowlist (`bypass = false`): excluded apps are omitted from `individual`.
            if (excluded) {
                manualInclude.remove(packageName)
                individual.remove(packageName)
                autoExcluded.remove(packageName)
            } else {
                manualInclude.add(packageName)
                promoted.remove(packageName)
                individual.add(packageName)
            }
        } else {
            DataStore.bypass = true
            if (excluded) {
                manualInclude.remove(packageName)
                individual.add(packageName)
                DataStore.proxyApps = true
            } else {
                manualInclude.add(packageName)
                promoted.remove(packageName)
                individual.remove(packageName)
                autoExcluded.remove(packageName)
            }
        }

        DataStore.ruProtectionManualInclude = RuProtectionPolicy.serializePackageList(manualInclude)
        DataStore.ruTelemetryAutoExcluded = RuProtectionPolicy.serializePackageList(promoted)
        DataStore.individual = RuProtectionPolicy.serializePackageList(individual)
        DataStore.ruProtectionAutoExcluded = RuProtectionPolicy.serializePackageList(autoExcluded)

        if (reloadIfRunning && DataStore.serviceState.started && DataStore.serviceMode == Key.MODE_VPN) {
            SagerNet.reloadService()
        }
    }

    @Synchronized
    fun resetAndApplyRuExclusions(
        installedPackages: Set<String>,
        context: Context = app,
    ): Int {
        DataStore.ruProtectionManualInclude = ""
        DataStore.bypass = true
        syncFromPackageCache(installedPackages, notifyReload = false, context = context)
        if (DataStore.serviceState.started && DataStore.serviceMode == Key.MODE_VPN) {
            SagerNet.reloadService()
        }
        return activeExcludedCount()
    }

    @Synchronized
    fun recordManualAppToggle(packageName: String, isChecked: Boolean, context: Context = app) {
        if (!DataStore.bypass) return
        val catalog = catalogPackages(context)
        val updated = RuProtectionPolicy.recordManualToggle(
            packageName = packageName,
            isExcludedInBypassMode = isChecked,
            bypassMode = true,
            catalogPackages = catalog,
            currentManualInclude = RuProtectionPolicy.parsePackageList(DataStore.ruProtectionManualInclude),
            currentAutoExcluded = RuProtectionPolicy.parsePackageList(DataStore.ruProtectionAutoExcluded),
        )
        DataStore.ruProtectionManualInclude = RuProtectionPolicy.serializePackageList(updated.manualInclude)
        DataStore.ruProtectionAutoExcluded = RuProtectionPolicy.serializePackageList(updated.autoExcluded)
        if (!isChecked && packageName in telemetryPromotedPackages()) {
            val promoted = telemetryPromotedPackages() - packageName
            DataStore.ruTelemetryAutoExcluded = RuProtectionPolicy.serializePackageList(promoted)
        }
    }

    @Synchronized
    fun recordAllRuAppsKeptInVpn(installedPackages: Set<String>, context: Context = app) {
        val catalog = catalogPackages(context)
        val installedCatalog = catalog.intersect(installedPackages)
        val manual = RuProtectionPolicy.parsePackageList(DataStore.ruProtectionManualInclude) + installedCatalog
        DataStore.ruProtectionManualInclude = RuProtectionPolicy.serializePackageList(manual)
        DataStore.ruProtectionAutoExcluded = ""
        DataStore.ruTelemetryAutoExcluded = ""
        DataStore.ruProtectionAutoProxyApps = false
    }

    fun activeExcludedCount(context: Context = app): Int {
        if (!DataStore.ruProtection) return 0
        if (DataStore.proxyApps && !DataStore.bypass) {
            val installedKeys = PackageCache.safeInstalledPackageKeys()
            if (installedKeys.isEmpty()) {
                return RuProtectionPolicy.parsePackageList(DataStore.ruProtectionAutoExcluded).size
            }
            val allowlist = RuProtectionPolicy.parsePackageList(DataStore.individual)
            val catalog = catalogPackages(context)
            return catalog.count { it in installedKeys && it != BuildConfig.APPLICATION_ID && it !in allowlist }
        }
        return RuProtectionPolicy.parsePackageList(DataStore.ruProtectionAutoExcluded).size
    }

    fun activeExclusions(installedPackages: Set<String>, context: Context = app): Set<String> {
        if (!DataStore.ruProtection) return emptySet()
        if (DataStore.proxyApps && !DataStore.bypass) return emptySet()
        val catalog = catalogPackages(context)
        val manualInclude = RuProtectionPolicy.parsePackageList(DataStore.ruProtectionManualInclude)
        return catalog
            .asSequence()
            .filter { it in installedPackages && it != BuildConfig.APPLICATION_ID }
            .filter { it !in manualInclude }
            .toCollection(LinkedHashSet())
    }
}
