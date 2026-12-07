package io.nekohasekai.sagernet.ui.tv

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.fragment.app.FragmentActivity
import io.nekohasekai.sagernet.R

/**
 * Shared TV & Phone configuration dialog for the bottom overlay alerts rendered on top of
 * YouTube and other fullscreen apps.
 *
 * Uses framework [AlertDialog] rather than AppCompat AlertDialog because [MainActivityTv] uses
 * `@style/Theme.Leanback.TunXBox` (not a `Theme.AppCompat` descendant).
 */
object TvOverlayUiHelper {

    fun openSettingsDialog(
        activity: FragmentActivity,
        onChanged: () -> Unit = {},
    ) {
        if (activity.isFinishing || activity.isDestroyed) return
        val currentMode = TvOverlayPreferences.mode
        val hasPerm = TvOverlayPreferences.canDrawSystemOverlays(activity)

        val entries = listOf(
            (if (currentMode == TvOverlayMode.ALL) "✓ " else "") +
                activity.getString(R.string.tv_overlay_mode_all) to {
                    applyModeWithPermissionPrompt(activity, TvOverlayMode.ALL, onChanged)
                },
            (if (currentMode == TvOverlayMode.ALERTS_ONLY) "✓ " else "") +
                activity.getString(R.string.tv_overlay_mode_alerts) to {
                    applyModeWithPermissionPrompt(activity, TvOverlayMode.ALERTS_ONLY, onChanged)
                },
            (if (currentMode == TvOverlayMode.OFF) "✓ " else "") +
                activity.getString(R.string.tv_overlay_mode_off) to {
                    TvOverlayPreferences.mode = TvOverlayMode.OFF
                    onChanged()
                    Toast.makeText(activity, R.string.tv_overlay_disabled_toast, Toast.LENGTH_SHORT).show()
                },
            activity.getString(
                R.string.tv_overlay_duration_menu,
                TvOverlayPreferences.durationSeconds,
            ) to {
                openDurationPickerDialog(activity, onChanged)
            },
            activity.getString(
                if (hasPerm) R.string.tv_overlay_perm_granted else R.string.tv_overlay_perm_grant,
            ) to {
                requestOverlayPermission(activity)
            },
            activity.getString(R.string.tv_overlay_test_now) to {
                TvStatusOverlayManager.showTestOverlay(activity)
            },
        )

        val statusTitle = activity.getString(
            R.string.tv_overlay_dialog_title,
            formatModeShort(activity, currentMode),
            if (hasPerm) activity.getString(R.string.tv_overlay_perm_ok_short)
            else activity.getString(R.string.tv_overlay_perm_missing_short),
        )

        AlertDialog.Builder(activity)
            .setTitle(statusTitle)
            .setItems(entries.map { it.first }.toTypedArray()) { _, which ->
                entries[which].second.invoke()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    fun openDurationPickerDialog(
        activity: FragmentActivity,
        onChanged: () -> Unit = {},
    ) {
        if (activity.isFinishing || activity.isDestroyed) return
        val currentSec = TvOverlayPreferences.durationSeconds
        val options = TvOverlayDurationPolicy.SUPPORTED_SECONDS
        val labels = options.map { sec ->
            val mark = if (sec == currentSec) "✓ " else ""
            val label = if (sec == TvOverlayDurationPolicy.DEFAULT_SECONDS) {
                activity.getString(R.string.tv_overlay_duration_option_default, sec)
            } else {
                activity.getString(R.string.tv_overlay_duration_option, sec)
            }
            mark + label
        }.toTypedArray()

        AlertDialog.Builder(activity)
            .setTitle(R.string.tv_overlay_duration_title)
            .setItems(labels) { _, which ->
                val chosen = options[which]
                TvOverlayPreferences.durationSeconds = chosen
                onChanged()
                TvStatusOverlayManager.showAppToast(
                    activity,
                    activity.getString(R.string.tv_overlay_duration_saved, chosen),
                )
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    fun formatTileSubtitle(context: Context): String {
        val mode = TvOverlayPreferences.mode
        val hasPerm = TvOverlayPreferences.canDrawSystemOverlays(context)
        val base = when (mode) {
            TvOverlayMode.OFF -> context.getString(R.string.tv_overlay_hint_off)
            TvOverlayMode.ALERTS_ONLY -> if (hasPerm) {
                context.getString(R.string.tv_overlay_hint_alerts_perm)
            } else {
                context.getString(R.string.tv_overlay_hint_alerts_fallback)
            }
            TvOverlayMode.ALL -> if (hasPerm) {
                context.getString(R.string.tv_overlay_hint_all_perm)
            } else {
                context.getString(R.string.tv_overlay_hint_all_fallback)
            }
        }
        return "$base · ${TvOverlayPreferences.durationSeconds}s"
    }

    private fun formatModeShort(context: Context, mode: TvOverlayMode): String = when (mode) {
        TvOverlayMode.OFF -> context.getString(R.string.tv_overlay_short_off)
        TvOverlayMode.ALERTS_ONLY -> context.getString(R.string.tv_overlay_short_alerts)
        TvOverlayMode.ALL -> context.getString(R.string.tv_overlay_short_all)
    }

    private fun applyModeWithPermissionPrompt(
        activity: FragmentActivity,
        mode: TvOverlayMode,
        onChanged: () -> Unit,
    ) {
        TvOverlayPreferences.mode = mode
        onChanged()
        if (activity.isFinishing || activity.isDestroyed) return
        if (!TvOverlayPreferences.canDrawSystemOverlays(activity) && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            AlertDialog.Builder(activity)
                .setTitle(R.string.tv_overlay_perm_needed_title)
                .setMessage(activity.getString(R.string.tv_overlay_perm_needed_body, activity.packageName))
                .setPositiveButton(R.string.tv_overlay_perm_open_settings) { _, _ ->
                    requestOverlayPermission(activity)
                }
                .setNeutralButton(R.string.tv_overlay_test_now) { _, _ ->
                    TvStatusOverlayManager.showTestOverlay(activity)
                }
                .setNegativeButton(android.R.string.ok, null)
                .show()
        } else {
            TvStatusOverlayManager.showTestOverlay(activity)
        }
    }

    fun requestOverlayPermission(activity: FragmentActivity) {
        if (activity.isFinishing || activity.isDestroyed) return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            Toast.makeText(activity, R.string.tv_overlay_perm_granted, Toast.LENGTH_SHORT).show()
            return
        }
        val candidates = listOf(
            Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:${activity.packageName}"),
            ),
            Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION),
        )
        val launched = candidates.any { intent ->
            intent.resolveActivity(activity.packageManager) != null &&
                runCatching {
                    activity.startActivity(intent)
                    true
                }.getOrDefault(false)
        }
        if (!launched && !activity.isFinishing && !activity.isDestroyed) {
            AlertDialog.Builder(activity)
                .setTitle(R.string.tv_overlay_perm_needed_title)
                .setMessage(activity.getString(R.string.tv_overlay_perm_unavailable_tv, activity.packageName))
                .setNeutralButton(R.string.tv_overlay_test_now) { _, _ ->
                    TvStatusOverlayManager.showTestOverlay(activity)
                }
                .setPositiveButton(android.R.string.ok, null)
                .show()
        }
    }
}
