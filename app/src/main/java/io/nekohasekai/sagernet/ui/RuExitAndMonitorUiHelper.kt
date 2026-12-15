package io.nekohasekai.sagernet.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.widget.TextView
import android.widget.Toast
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.database.SagerDatabase
import io.nekohasekai.sagernet.ktx.onMainDispatcher
import io.nekohasekai.sagernet.ktx.runOnDefaultDispatcher

object RuExitAndMonitorUiHelper {

    internal val EXAMPLE_SINGBOX_EXIT_VPS_JSON = """
        {
          "inbounds": [
            {
              "type": "shadowsocks",
              "tag": "ss-in",
              "listen": "::",
              "listen_port": 8443,
              "method": "2022-blake3-aes-128-gcm",
              "password": "CHANGE_TO_OPENSSL_RAND_BASE64_16"
            }
          ],
          "outbounds": [
            {
              "type": "direct",
              "tag": "direct"
            }
          ]
        }
    """.trimIndent()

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
                    if (DataStore.globalExitProxyEnabled) {
                        DataStore.globalExitProxyEnabled = false
                        onUpdated()
                    }
                    showExitVpsSetupGuideDialog(activity, showEmptyHint = true)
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
                    .setNeutralButton(R.string.global_exit_vps_guide_btn) { _, _ ->
                        showExitVpsSetupGuideDialog(activity)
                    }
                    .setNegativeButton(android.R.string.cancel, null)
                    .show()
            }
        }
    }

    fun showExitVpsSetupGuideDialog(activity: Activity, showEmptyHint: Boolean = false) {
        if (activity.isFinishing || activity.isDestroyed) return
        val guide = activity.getString(R.string.global_exit_vps_guide_body)
        val message = if (showEmptyHint) {
            activity.getString(R.string.global_exit_vps_no_profiles) + "\n\n" + guide
        } else {
            guide
        }
        val dialog = AlertDialog.Builder(activity)
            .setTitle(R.string.global_exit_vps_guide_title)
            .setMessage(message)
            .setNeutralButton(R.string.global_exit_vps_copy_json_btn) { _, _ ->
                val clipboard = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("sing-box Exit VPS", EXAMPLE_SINGBOX_EXIT_VPS_JSON))
                Toast.makeText(activity, R.string.global_exit_vps_json_copied, Toast.LENGTH_SHORT).show()
            }
            .setPositiveButton(android.R.string.ok, null)
            .show()
        val isTv = activity.packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK)
        if (!isTv) {
            dialog.findViewById<TextView>(android.R.id.message)?.setTextIsSelectable(true)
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
