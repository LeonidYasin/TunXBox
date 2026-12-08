package io.nekohasekai.sagernet.byedpi

import android.app.AlertDialog
import android.content.Context
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.lifecycleScope
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.GroupManager
import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.database.SagerDatabase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Shared TV/Phone dialogs for configuring ByeDPI presets, running speed-verified auto-tuning,
 * and creating standalone local ByeDPI profiles.
 *
 * Uses framework [AlertDialog] so dialogs open safely under `Theme.Leanback.TunXBox` on TV
 * as well as `Theme.SagerNet` on phones.
 */
object ByeDpiUiHelper {

    fun openProfileByeDpiDialog(
        activity: FragmentActivity,
        entity: ProxyEntity,
        isActiveProfile: Boolean,
        onChanged: () -> Unit,
    ) {
        if (activity.isFinishing || activity.isDestroyed) return
        val bean = runCatching { entity.requireBean() }.getOrNull()
        if (!ByeDpiPresets.supportsByeDpiBean(bean)) {
            AlertDialog.Builder(activity)
                .setTitle(R.string.byedpi_profile_action)
                .setMessage(R.string.byedpi_unsupported_protocol)
                .setPositiveButton(android.R.string.ok, null)
                .show()
            return
        }

        val isStandalone = ByeDpiPresets.isStandaloneByeDpiBean(bean)
        val cfg = ByeDpiProfileStore.getConfig(entity.id)
        val autoChosen = cfg.autoPickedPresetId?.let { id ->
            if (id == ByeDpiPresets.MODE_OFF) activity.getString(R.string.byedpi_direct_short)
            else ByeDpiPresets.findPreset(id)?.localizedShortLabel(activity) ?: id
        }
        val autoSpeed = ByeDpiProfileStore.formatMbpsShort(cfg.chosenSpeedBps)

        val entries = mutableListOf<Pair<String, () -> Unit>>()
        entries += activity.getString(R.string.byedpi_action_auto_tune) to {
            runAutoTuneWithProgress(activity, entity, isActiveProfile, onChanged)
        }

        val autoMark = if (cfg.mode == ByeDpiPresets.MODE_AUTO) "✓ " else ""
        val autoDetail = buildString {
            append(activity.getString(R.string.byedpi_mode_auto_label))
            if (autoChosen != null) {
                append(" (").append(autoChosen)
                if (autoSpeed != null) append(" · ").append(autoSpeed)
                append(")")
            }
        }
        entries += "$autoMark$autoDetail" to {
            ByeDpiProfileStore.setMode(entity.id, ByeDpiPresets.MODE_AUTO)
            notifyUpdated(activity, isActiveProfile, onChanged)
        }

        if (!isStandalone) {
            val offMark = if (cfg.mode == ByeDpiPresets.MODE_OFF) "✓ " else ""
            entries += "$offMark${activity.getString(R.string.byedpi_mode_off_label)}" to {
                ByeDpiProfileStore.setMode(entity.id, ByeDpiPresets.MODE_OFF)
                notifyUpdated(activity, isActiveProfile, onChanged)
            }
        }

        ByeDpiPresets.PRESETS.forEach { preset ->
            val mark = if (cfg.mode == preset.id) "✓ " else ""
            entries += "$mark${preset.localizedLabel(activity)} — ${preset.localizedSummary(activity)}" to {
                ByeDpiProfileStore.setMode(entity.id, preset.id)
                notifyUpdated(activity, isActiveProfile, onChanged)
            }
        }

        val statusHeader = ByeDpiProfileStore.formatStatusLabel(entity.id, entity)
        val title = if (statusHeader != null) {
            "${entity.displayName()} · $statusHeader"
        } else {
            activity.getString(R.string.byedpi_dialog_title, entity.displayName())
        }

        AlertDialog.Builder(activity)
            .setTitle(title)
            .setItems(entries.map { it.first }.toTypedArray()) { _, which ->
                entries[which].second.invoke()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun runAutoTuneWithProgress(
        activity: FragmentActivity,
        entity: ProxyEntity,
        isActiveProfile: Boolean,
        onChanged: () -> Unit,
    ) {
        val statusText = TextView(activity).apply {
            text = activity.getString(R.string.byedpi_tuning_preparing)
            textSize = 16f
            setPadding(32, 20, 32, 20)
        }
        val body = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 16, 24, 8)
            addView(ProgressBar(activity))
            addView(statusText)
        }
        var job: Job? = null
        val progressDialog = AlertDialog.Builder(activity)
            .setTitle(activity.getString(R.string.byedpi_tuning_title, entity.displayName()))
            .setView(body)
            .setNegativeButton(android.R.string.cancel) { _, _ -> job?.cancel() }
            .setOnCancelListener { job?.cancel() }
            .show()

        job = activity.lifecycleScope.launch {
            try {
                val report = ByeDpiAutoTuner.tuneProfile(entity, quickMode = false) { progress ->
                    activity.runOnUiThread {
                        if (!progressDialog.isShowing) return@runOnUiThread
                        val lastNote = progress.lastCandidate?.let { last ->
                            val sp = ByeDpiProfileStore.formatMbpsShort(last.speedBps)
                            if (!last.available) activity.getString(R.string.byedpi_tune_prev_unavailable)
                            else if (sp != null) activity.getString(R.string.byedpi_tune_prev_speed, sp, last.latencyMs)
                            else activity.getString(R.string.byedpi_tune_prev_latency, last.latencyMs)
                        }
                        statusText.text = buildString {
                            append(activity.getString(R.string.byedpi_tuning_step, progress.completed + 1, progress.total, progress.currentLabel))
                            if (lastNote != null) append("\n").append(lastNote)
                        }
                    }
                }
                progressDialog.dismiss()
                if (report == null) {
                    Toast.makeText(activity, R.string.byedpi_unsupported_protocol, Toast.LENGTH_SHORT).show()
                    return@launch
                }
                GroupManager.postReload(entity.groupId)
                onChanged()
                if (isActiveProfile && DataStore.serviceState.started) {
                    SagerNet.reloadService()
                }
                if (!activity.isFinishing && !activity.isDestroyed) {
                    AlertDialog.Builder(activity)
                        .setTitle(activity.getString(R.string.byedpi_tuning_done_title, entity.displayName()))
                        .setMessage(ByeDpiAutoTuner.formatReportSummary(report))
                        .setPositiveButton(android.R.string.ok, null)
                        .show()
                }
            } catch (_: CancellationException) {
                progressDialog.dismiss()
            } catch (_: Exception) {
                progressDialog.dismiss()
                Toast.makeText(activity, R.string.tv_operation_failed, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun notifyUpdated(
        activity: FragmentActivity,
        isActiveProfile: Boolean,
        onChanged: () -> Unit,
    ) {
        onChanged()
        if (isActiveProfile && DataStore.serviceState.started) {
            SagerNet.reloadService()
            Toast.makeText(activity, R.string.byedpi_applied_reloaded, Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(activity, R.string.byedpi_applied, Toast.LENGTH_SHORT).show()
        }
    }

    suspend fun createOrGetStandaloneProfile(
        context: Context,
        groupId: Long,
    ): ProxyEntity = withContext(Dispatchers.IO) {
        val targetGroupId = if (groupId > 0L) groupId else SagerDatabase.groupDao.allGroups().firstOrNull()?.id ?: groupId
        val created = ByeDpiProfileStore.ensureStandaloneProfile(targetGroupId)
        GroupManager.postReload(created.groupId)
        withContext(Dispatchers.Main) {
            Toast.makeText(
                context,
                context.getString(R.string.byedpi_standalone_created, created.displayName()),
                Toast.LENGTH_SHORT,
            ).show()
        }
        created
    }
}
