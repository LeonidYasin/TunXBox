package io.nekohasekai.sagernet.ui

import android.app.Activity
import android.content.Context
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.database.SagerDatabase
import io.nekohasekai.sagernet.ktx.onMainDispatcher
import io.nekohasekai.sagernet.ktx.runOnDefaultDispatcher

object RuExitAndMonitorUiHelper {

    fun formatExitVpsSummary(context: Context): String {
        if (!DataStore.globalExitProxyEnabled) {
            return context.getString(R.string.global_exit_vps_off)
        }
        val id = DataStore.globalExitProxy
        if (id <= 0L) {
            return context.getString(R.string.global_exit_vps_not_selected)
        }
        val entity = runCatching { SagerDatabase.proxyDao.getById(id) }.getOrNull()
            ?: return context.getString(R.string.global_exit_vps_missing)
        val bean = runCatching { entity.requireBean() }.getOrNull()
        val endpoint = if (bean != null && bean.serverAddress.isNotBlank()) {
            "${bean.serverAddress}:${bean.serverPort}"
        } else {
            entity.displayType()
        }
        return context.getString(R.string.global_exit_vps_active_fmt, entity.displayName(), endpoint)
    }

    fun openExitVpsDialog(activity: Activity, onUpdated: () -> Unit = {}) {
        runOnDefaultDispatcher {
            val groups = SagerDatabase.groupDao.allGroups().associateBy { it.id }
            val candidates = groups.keys.flatMap { gid ->
                SagerDatabase.proxyDao.getByGroup(gid)
            }.filter { it.type != ProxyEntity.TYPE_CHAIN }
            onMainDispatcher {
                if (activity.isFinishing || activity.isDestroyed) return@onMainDispatcher
                if (candidates.isEmpty()) {
                    Toast.makeText(activity, R.string.global_exit_vps_no_profiles, Toast.LENGTH_LONG).show()
                    return@onMainDispatcher
                }
                val labels = mutableListOf<String>()
                val handlers = mutableListOf<() -> Unit>()

                if (DataStore.globalExitProxyEnabled) {
                    labels += activity.getString(R.string.global_exit_vps_disable_item)
                    handlers += {
                        DataStore.globalExitProxyEnabled = false
                        if (DataStore.serviceState.started) SagerNet.reloadService()
                        Toast.makeText(
                            activity,
                            activity.getString(R.string.global_exit_vps_applied, activity.getString(R.string.global_exit_vps_off)),
                            Toast.LENGTH_SHORT,
                        ).show()
                        onUpdated()
                    }
                }

                val currentExitId = DataStore.globalExitProxy
                for (profile in candidates) {
                    val groupName = groups[profile.groupId]?.displayName().orEmpty()
                    val bean = runCatching { profile.requireBean() }.getOrNull()
                    val hostPort = if (bean != null && bean.serverAddress.isNotBlank()) {
                        "${bean.serverAddress}:${bean.serverPort}"
                    } else {
                        profile.displayType()
                    }
                    val prefix = if (profile.id == currentExitId && DataStore.globalExitProxyEnabled) "★ " else ""
                    labels += "$prefix${profile.displayName()} [$groupName · $hostPort]"
                    handlers += {
                        DataStore.globalExitProxy = profile.id
                        DataStore.globalExitProxyEnabled = true
                        if (DataStore.serviceState.started) SagerNet.reloadService()
                        Toast.makeText(
                            activity,
                            activity.getString(R.string.global_exit_vps_applied, profile.displayName()),
                            Toast.LENGTH_SHORT,
                        ).show()
                        onUpdated()
                    }
                }

                AlertDialog.Builder(activity)
                    .setTitle(R.string.global_exit_vps_title)
                    .setItems(labels.toTypedArray()) { _, which ->
                        handlers.getOrNull(which)?.invoke()
                    }
                    .setNegativeButton(android.R.string.cancel, null)
                    .show()
            }
        }
    }

    fun toggleProfileAsExitVps(activity: Activity, entity: ProxyEntity, onUpdated: () -> Unit = {}) {
        val currentlyThis = DataStore.globalExitProxyEnabled && DataStore.globalExitProxy == entity.id
        if (currentlyThis) {
            DataStore.globalExitProxyEnabled = false
            if (DataStore.serviceState.started) SagerNet.reloadService()
            Toast.makeText(
                activity,
                activity.getString(R.string.global_exit_vps_applied, activity.getString(R.string.global_exit_vps_off)),
                Toast.LENGTH_SHORT,
            ).show()
        } else {
            DataStore.globalExitProxy = entity.id
            DataStore.globalExitProxyEnabled = true
            if (DataStore.serviceState.started) SagerNet.reloadService()
            Toast.makeText(
                activity,
                activity.getString(R.string.global_exit_vps_applied, entity.displayName()),
                Toast.LENGTH_SHORT,
            ).show()
        }
        onUpdated()
    }
}
