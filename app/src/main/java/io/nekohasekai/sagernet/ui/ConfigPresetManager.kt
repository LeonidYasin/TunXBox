package io.nekohasekai.sagernet.ui

import android.app.Activity
import android.content.Context
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.bg.RuProtectionManager
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.SagerDatabase
import io.nekohasekai.sagernet.ktx.onMainDispatcher
import io.nekohasekai.sagernet.ktx.runOnDefaultDispatcher
import io.nekohasekai.sagernet.ui.tv.AiCapabilityProbe
import io.nekohasekai.sagernet.ui.tv.AiCapabilityStore
import io.nekohasekai.sagernet.ui.tv.AutoFailoverPresetPolicy
import io.nekohasekai.sagernet.ui.tv.ProfileQualityBackgroundManager
import io.nekohasekai.sagernet.ui.tv.ProfileQualityStore
import io.nekohasekai.sagernet.ui.tv.TvAutoFailoverPreferences
import io.nekohasekai.sagernet.ui.tv.toFailoverCandidateInfo

/**
 * Applies [SetupPlan] presets safely across DataStore, RU Protection exclusions,
 * background quality monitor, and optional Auto-Failover / AI probe / Exit VPS selection.
 */
object ConfigPresetManager {

    data class ApplyOutcome(
        val failoverCount: Int = 0,
        val aiProbeTriggered: Boolean = false,
        val needsExitVpsPick: Boolean = false,
    )

    suspend fun applyPlan(context: Context, plan: SetupPlan): ApplyOutcome {
        val appContext = context.applicationContext
        DataStore.serviceMode = plan.serviceMode
        DataStore.appMonitorEnabled = plan.appMonitorEnabled
        DataStore.appMonitorAutoExcludeRu = plan.appMonitorAutoExcludeRu
        DataStore.bypassLan = plan.bypassLan
        DataStore.bypassLanInCore = plan.bypassLanInCore
        DataStore.allowAccess = plan.allowAccess
        DataStore.appendHttpProxy = plan.appendHttpProxy
        DataStore.directDns = plan.directDns
        DataStore.remoteDns = plan.remoteDns
        DataStore.enableDnsRouting = plan.enableDnsRouting
        DataStore.enableFakeDns = plan.enableFakeDns
        DataStore.ipv6Mode = plan.ipv6Mode
        DataStore.trafficSniffing = plan.trafficSniffing
        DataStore.resolveDestination = plan.resolveDestination
        DataStore.tunImplementation = plan.tunImplementation
        DataStore.mtu = plan.mtu
        DataStore.networkChangeResetConnections = plan.networkChangeResetConnections
        DataStore.wakeResetConnections = plan.wakeResetConnections

        RuProtectionManager.setEnabled(plan.ruProtection, appContext, reloadIfRunning = false)

        ProfileQualityBackgroundManager.setMeasureSpeedEnabled(appContext, plan.measureQualitySpeed)
        ProfileQualityBackgroundManager.setIntervalMinutes(appContext, plan.qualityCheckIntervalMinutes)

        if (!plan.enableExitVps && plan.sourceLabel != SetupPresetId.STATIC_EXIT_VPS.stableKey) {
            // Keep existing Exit VPS untouched unless user specifically ran a preset disabling/enabling it.
        }
        val needsExitVpsPick = if (plan.enableExitVps) {
            if (DataStore.globalExitProxy > 0L) {
                DataStore.globalExitProxyEnabled = true
                false
            } else {
                true
            }
        } else {
            false
        }

        var failoverCount = 0
        var aiTriggered = false
        val all = SagerDatabase.proxyDao.getAll()
        val groupId = DataStore.selectedGroup
        val scoped = all.filter { groupId <= 0L || it.groupId == groupId }.ifEmpty { all }
        val candidates = scoped.map { it.toFailoverCandidateInfo() }
        val stats = ProfileQualityStore.readAll()

        when (plan.failoverChoice) {
            WizardFailoverChoice.KEEP_CURRENT -> Unit
            WizardFailoverChoice.BEST_FAST -> {
                val ids = AutoFailoverPresetPolicy.pickBestFastIds(candidates, stats)
                if (ids.isNotEmpty()) {
                    TvAutoFailoverPreferences.fallbackOrder = ids
                    TvAutoFailoverPreferences.smartRankingEnabled = true
                    TvAutoFailoverPreferences.enabled = true
                    if (DataStore.selectedProxy !in ids) {
                        DataStore.selectedProxy = ids.first()
                    }
                    failoverCount = ids.size
                }
            }
            WizardFailoverChoice.ALL_WORKING -> {
                val ids = AutoFailoverPresetPolicy.pickAllWorkingIds(candidates, stats)
                if (ids.isNotEmpty()) {
                    TvAutoFailoverPreferences.fallbackOrder = ids
                    TvAutoFailoverPreferences.smartRankingEnabled = true
                    TvAutoFailoverPreferences.enabled = true
                    failoverCount = ids.size
                }
            }
            WizardFailoverChoice.AI_VERIFIED -> {
                val now = System.currentTimeMillis()
                val freshReports = AiCapabilityStore.readAll(appContext).filterValues { it.isFresh(now) }
                val cachedIds = AutoFailoverPresetPolicy.pickAiVerifiedIds(
                    candidates = candidates,
                    aiReports = freshReports,
                    statsById = stats,
                    nowMs = now,
                )
                if (cachedIds.isNotEmpty()) {
                    TvAutoFailoverPreferences.fallbackOrder = cachedIds
                    TvAutoFailoverPreferences.smartRankingEnabled = true
                    TvAutoFailoverPreferences.enabled = true
                    DataStore.selectedProxy = cachedIds.first()
                    failoverCount = cachedIds.size
                }
                if (plan.runAiProbe && scoped.isNotEmpty()) {
                    aiTriggered = true
                }
            }
        }

        if (DataStore.serviceState.started) {
            SagerNet.reloadService()
        }
        DataStore.setupWizardCompleted = true

        return ApplyOutcome(
            failoverCount = failoverCount,
            aiProbeTriggered = aiTriggered,
            needsExitVpsPick = needsExitVpsPick,
        )
    }

    fun formatPlanSummary(context: Context, plan: SetupPlan): String {
        val on = context.getString(R.string.wizard_state_on)
        val off = context.getString(R.string.wizard_state_off)
        val tun = when (plan.tunImplementation) {
            0 -> "gVisor"
            1 -> "System"
            else -> "Mixed"
        }
        val intervalLabel = if (plan.qualityCheckIntervalMinutes > 0) "${plan.qualityCheckIntervalMinutes}m" else off
        val failoverLabel = when (plan.failoverChoice) {
            WizardFailoverChoice.KEEP_CURRENT -> context.getString(R.string.wizard_q4_keep)
            WizardFailoverChoice.BEST_FAST -> context.getString(R.string.wizard_q4_best)
            WizardFailoverChoice.ALL_WORKING -> context.getString(R.string.wizard_q4_all)
            WizardFailoverChoice.AI_VERIFIED -> context.getString(R.string.wizard_q4_ai)
        }
        return listOf(
            context.getString(R.string.wizard_summary_ru, if (plan.ruProtection) on else off),
            context.getString(R.string.wizard_summary_dns, plan.directDns, plan.remoteDns, if (plan.enableFakeDns) on else off),
            context.getString(R.string.wizard_summary_lan, if (plan.bypassLan) on else off, if (plan.allowAccess) on else off),
            context.getString(R.string.wizard_summary_stability, tun, if (plan.wakeResetConnections) on else off, intervalLabel),
            context.getString(R.string.wizard_summary_failover, failoverLabel),
        ).joinToString("\n")
    }
}

/**
 * Shared interactive Setup Wizard and Settings Help dialogs usable from both Settings and Navigation.
 */
object SetupWizardUi {

    fun presetTitle(context: Context, preset: SetupPresetId): String = context.getString(
        when (preset) {
            SetupPresetId.RU_OPTIMAL -> R.string.wizard_preset_ru_optimal_title
            SetupPresetId.TV_STREAMING -> R.string.wizard_preset_tv_title
            SetupPresetId.AI_COMPAT -> R.string.wizard_preset_ai_title
            SetupPresetId.STATIC_EXIT_VPS -> R.string.wizard_preset_vps_title
            SetupPresetId.FULL_TUNNEL -> R.string.wizard_preset_full_title
        },
    )

    fun presetDescription(context: Context, preset: SetupPresetId): String = context.getString(
        when (preset) {
            SetupPresetId.RU_OPTIMAL -> R.string.wizard_preset_ru_optimal_desc
            SetupPresetId.TV_STREAMING -> R.string.wizard_preset_tv_desc
            SetupPresetId.AI_COMPAT -> R.string.wizard_preset_ai_desc
            SetupPresetId.STATIC_EXIT_VPS -> R.string.wizard_preset_vps_desc
            SetupPresetId.FULL_TUNNEL -> R.string.wizard_preset_full_desc
        },
    )

    fun openMainWizardDialog(activity: Activity, onApplied: () -> Unit = {}) {
        val presets = SetupPresetId.entries
        val labels = presets.map { presetTitle(activity, it) } +
            activity.getString(R.string.wizard_start_guided_btn)

        AlertDialog.Builder(activity)
            .setTitle(R.string.menu_setup_wizard)
            .setItems(labels.toTypedArray()) { _, index ->
                if (index < presets.size) {
                    confirmAndApplyPreset(activity, presets[index], onApplied)
                } else {
                    startGuidedWizard(activity, onApplied)
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    fun confirmAndApplyPreset(activity: Activity, preset: SetupPresetId, onApplied: () -> Unit = {}) {
        val title = presetTitle(activity, preset)
        val plan = ConfigPresetPolicy.presetPlan(preset)
        val body = buildString {
            append(presetDescription(activity, preset)).append("\n\n")
            append(ConfigPresetManager.formatPlanSummary(activity, plan))
        }
        AlertDialog.Builder(activity)
            .setTitle(activity.getString(R.string.wizard_preview_title, title))
            .setMessage(body)
            .setPositiveButton(R.string.wizard_apply_btn) { _, _ ->
                executeApply(activity, title, plan, onApplied)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    fun startGuidedWizard(activity: Activity, onApplied: () -> Unit = {}) {
        val defaultTv = io.nekohasekai.sagernet.SagerNet.isTv
        var answers = WizardAnswers(tvDevice = defaultTv)

        AlertDialog.Builder(activity)
            .setTitle(R.string.wizard_q1_title)
            .setSingleChoiceItems(
                arrayOf(
                    activity.getString(R.string.wizard_q1_ru),
                    activity.getString(R.string.wizard_q1_full),
                ),
                0,
            ) { dialog1, which1 ->
                dialog1.dismiss()
                answers = answers.copy(inRussiaDirectRu = which1 == 0)
                askDeviceQuestion(activity, answers, onApplied)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun askDeviceQuestion(activity: Activity, current: WizardAnswers, onApplied: () -> Unit) {
        val checked = if (current.tvDevice) 0 else 1
        AlertDialog.Builder(activity)
            .setTitle(R.string.wizard_q2_title)
            .setSingleChoiceItems(
                arrayOf(
                    activity.getString(R.string.wizard_q2_tv),
                    activity.getString(R.string.wizard_q2_phone),
                ),
                checked,
            ) { dialog2, which2 ->
                dialog2.dismiss()
                val next = current.copy(tvDevice = which2 == 0)
                askLanQuestion(activity, next, onApplied)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun askLanQuestion(activity: Activity, current: WizardAnswers, onApplied: () -> Unit) {
        AlertDialog.Builder(activity)
            .setTitle(R.string.wizard_q3_title)
            .setSingleChoiceItems(
                arrayOf(
                    activity.getString(R.string.wizard_q3_local),
                    activity.getString(R.string.wizard_q3_lan),
                ),
                0,
            ) { dialog3, which3 ->
                dialog3.dismiss()
                val next = current.copy(shareOverLan = which3 == 1)
                askFailoverQuestion(activity, next, onApplied)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun askFailoverQuestion(activity: Activity, current: WizardAnswers, onApplied: () -> Unit) {
        AlertDialog.Builder(activity)
            .setTitle(R.string.wizard_q4_title)
            .setSingleChoiceItems(
                arrayOf(
                    activity.getString(R.string.wizard_q4_best),
                    activity.getString(R.string.wizard_q4_all),
                    activity.getString(R.string.wizard_q4_ai),
                    activity.getString(R.string.wizard_q4_keep),
                ),
                0,
            ) { dialog4, which4 ->
                dialog4.dismiss()
                val choice = when (which4) {
                    0 -> WizardFailoverChoice.BEST_FAST
                    1 -> WizardFailoverChoice.ALL_WORKING
                    2 -> WizardFailoverChoice.AI_VERIFIED
                    else -> WizardFailoverChoice.KEEP_CURRENT
                }
                val finalAnswers = current.copy(failoverChoice = choice)
                val plan = ConfigPresetPolicy.buildGuidedPlan(finalAnswers)
                val title = activity.getString(R.string.wizard_section_guided)
                AlertDialog.Builder(activity)
                    .setTitle(activity.getString(R.string.wizard_preview_title, title))
                    .setMessage(ConfigPresetManager.formatPlanSummary(activity, plan))
                    .setPositiveButton(R.string.wizard_apply_btn) { _, _ ->
                        executeApply(activity, title, plan, onApplied)
                    }
                    .setNegativeButton(android.R.string.cancel, null)
                    .show()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    fun executeApply(activity: Activity, label: String, plan: SetupPlan, onApplied: () -> Unit) {
        runOnDefaultDispatcher {
            val appContext = activity.applicationContext
            val outcome = ConfigPresetManager.applyPlan(appContext, plan)
            if (outcome.aiProbeTriggered) {
                onMainDispatcher {
                    if (!activity.isFinishing && !activity.isDestroyed) {
                        Toast.makeText(activity, R.string.wizard_applied_with_ai_toast, Toast.LENGTH_SHORT).show()
                    }
                }
                val all = SagerDatabase.proxyDao.getAll()
                val gid = DataStore.selectedGroup
                val scoped = all.filter { gid <= 0L || it.groupId == gid }.ifEmpty { all }
                val reports = AiCapabilityProbe.probeCandidates(appContext, scoped, forceRefresh = true)
                val stats = ProfileQualityStore.readAll()
                val aiIds = AutoFailoverPresetPolicy.pickAiVerifiedIds(
                    scoped.map { it.toFailoverCandidateInfo() },
                    reports,
                    stats,
                )
                if (aiIds.isNotEmpty()) {
                    TvAutoFailoverPreferences.fallbackOrder = aiIds
                    TvAutoFailoverPreferences.smartRankingEnabled = true
                    TvAutoFailoverPreferences.enabled = true
                    DataStore.selectedProxy = aiIds.first()
                    if (DataStore.serviceState.started) {
                        SagerNet.reloadService()
                    }
                }
            }
            onMainDispatcher {
                if (activity.isFinishing || activity.isDestroyed) return@onMainDispatcher
                if (!outcome.aiProbeTriggered) {
                    Toast.makeText(
                        activity,
                        activity.getString(R.string.wizard_applied_toast, label),
                        Toast.LENGTH_LONG,
                    ).show()
                }
                if (outcome.needsExitVpsPick) {
                    RuExitAndMonitorUiHelper.openExitVpsDialog(activity, onApplied)
                } else {
                    onApplied()
                }
            }
        }
    }

    fun showSettingHelpDialog(activity: Activity, key: String, onOpenWizard: (() -> Unit)? = null) {
        val entry = SettingsHelpCatalog.findByKey(key) ?: return
        val builder = AlertDialog.Builder(activity)
            .setTitle(entry.titleRes)
            .setMessage(SettingsHelpCatalog.formatEntryCard(activity, entry))
            .setPositiveButton(android.R.string.ok, null)
        if (onOpenWizard != null) {
            builder.setNeutralButton(R.string.help_open_wizard_btn) { _, _ -> onOpenWizard() }
        }
        builder.show()
    }

    fun showSettingsHelpCatalogDialog(activity: Activity, onOpenWizard: (() -> Unit)? = null) {
        val items = SettingsHelpCatalog.entries
        val labels = items.map { entry ->
            val title = activity.getString(entry.titleRes)
            val value = SettingsHelpCatalog.currentValueLabel(activity, entry.key)
            if (value.isNotBlank()) "$title [$value]" else title
        }.toTypedArray()

        val builder = AlertDialog.Builder(activity)
            .setTitle(R.string.settings_help_catalog_title)
            .setItems(labels) { _, which ->
                items.getOrNull(which)?.let { chosen ->
                    showSettingHelpDialog(activity, chosen.key, onOpenWizard)
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
        if (onOpenWizard != null) {
            builder.setNeutralButton(R.string.help_open_wizard_btn) { _, _ -> onOpenWizard() }
        }
        builder.show()
    }
}
