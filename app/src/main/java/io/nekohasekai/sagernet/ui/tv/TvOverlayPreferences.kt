package io.nekohasekai.sagernet.ui.tv

import android.content.Context
import android.os.Build
import android.provider.Settings
import io.nekohasekai.sagernet.database.DataStore

/**
 * Cross-process TV overlay notification preferences persisted in `DataStore.configurationStore`
 * so `:bg` VPN service and foreground UI stay synchronized without restarts.
 */
object TvOverlayPreferences {
    private const val KEY_MODE = "tunxbox_tv_overlay_mode_v1"
    private const val KEY_DURATION_SECONDS = "tunxbox_tv_overlay_duration_sec_v1"

    var mode: TvOverlayMode
        get() = TvOverlayMode.fromId(runCatching { DataStore.configurationStore.getString(KEY_MODE) }.getOrNull())
        set(value) {
            runCatching { DataStore.configurationStore.putString(KEY_MODE, value.id) }
        }

    var durationSeconds: Int
        get() {
            val raw = runCatching {
                DataStore.configurationStore.getInt(KEY_DURATION_SECONDS, TvOverlayDurationPolicy.DEFAULT_SECONDS)
            }.getOrDefault(TvOverlayDurationPolicy.DEFAULT_SECONDS)
            return TvOverlayDurationPolicy.normalizeSeconds(raw)
        }
        set(value) {
            runCatching {
                DataStore.configurationStore.putInt(
                    KEY_DURATION_SECONDS,
                    TvOverlayDurationPolicy.normalizeSeconds(value),
                )
            }
        }

    val durationMs: Long
        get() = durationSeconds * 1_000L

    fun isEnabled(): Boolean = mode != TvOverlayMode.OFF

    fun canDrawSystemOverlays(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            runCatching { Settings.canDrawOverlays(context) }.getOrDefault(false)
        } else {
            true
        }
    }
}
