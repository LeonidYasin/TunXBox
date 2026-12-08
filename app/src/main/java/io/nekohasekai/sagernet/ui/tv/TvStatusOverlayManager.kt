package io.nekohasekai.sagernet.ui.tv

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.group.SubscriptionFailureCategory
import io.nekohasekai.sagernet.ktx.Logs
import io.nekohasekai.sagernet.utils.AppLanguage

/**
 * Renders a non-focusable, D-pad-safe bottom floating status banner on top of YouTube and other
 * fullscreen TV/phone apps using `SYSTEM_ALERT_WINDOW`, with graceful fallback when overlay
 * permission is unavailable.
 */
object TvStatusOverlayManager {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val gate = TvOverlayCooldownGate()

    private var rootView: LinearLayout? = null
    private var accentBar: View? = null
    private var badgeView: TextView? = null
    private var titleView: TextView? = null
    private var detailView: TextView? = null
    private var activeToast: Toast? = null
    private var toastContinuationRunnable: Runnable? = null
    private var dismissRunnable: Runnable? = null

    fun showAppToast(context: Context, text: String) {
        if (text.isBlank()) return
        io.nekohasekai.sagernet.ui.diagnostics.DiagnosticTimeline.recordAsync(
            stage = "UI_TOAST",
            code = "SHOW",
            detail = text,
            process = "app",
        )
        val appContext = context.applicationContext ?: context
        val durationMs = TvOverlayPreferences.durationMs
        mainHandler.post {
            showToastForDuration(appContext, text, durationMs)
        }
    }

    fun resetSessionGate() {
        gate.reset()
    }

    fun showTestOverlay(context: Context) {
        postMessage(
            context,
            TvOverlayMessage(
                kind = TvOverlayEventKind.TEST,
                severity = TvOverlaySeverity.INFO,
                title = AppLanguage.string(context, R.string.tv_overlay_test_title) {
                    "TunXBox · TV overlay check"
                },
                detail = AppLanguage.string(context, R.string.tv_overlay_test_detail) {
                    "Bottom alerts for connection state, stalls and auto-switch appear here over fullscreen apps."
                },
            ),
            bypassGate = true,
        )
    }

    fun notifyConnected(
        context: Context,
        profileName: String,
        byeDpiLabel: String? = null,
        afterFailover: Boolean = false,
    ) {
        val kind = if (afterFailover) TvOverlayEventKind.RECOVERED else TvOverlayEventKind.MANUAL_CONNECTED
        val detail = buildString {
            append(
                AppLanguage.string(context, R.string.tv_overlay_profile_label, profileName.ifBlank { "VPN" }) {
                    "Profile: ${profileName.ifBlank { "VPN" }}"
                },
            )
            if (!byeDpiLabel.isNullOrBlank()) append(" · ").append(byeDpiLabel)
        }
        postMessage(
            context,
            TvOverlayMessage(
                kind = kind,
                severity = TvOverlaySeverity.SUCCESS,
                title = if (afterFailover) {
                    AppLanguage.string(context, R.string.tv_overlay_connected_failover) { "Auto-failover completed" }
                } else {
                    AppLanguage.string(context, R.string.tv_overlay_connected) { "VPN connected" }
                },
                detail = detail,
            ),
        )
    }

    fun notifyFirstProbeFailure(
        context: Context,
        profileName: String,
        category: SubscriptionFailureCategory?,
        autoFailoverEnabled: Boolean,
    ) {
        val reason = TvOverlayFailureText.describeCategory(category, context)
        val nextAction = if (autoFailoverEnabled) {
            AppLanguage.string(context, R.string.tv_overlay_recheck_failover) {
                "re-checking in 10 s, otherwise switching profile"
            }
        } else {
            AppLanguage.string(context, R.string.tv_overlay_recheck_only) {
                "re-checking in 10 s"
            }
        }
        val activeName = profileName.ifBlank {
            AppLanguage.string(context, R.string.tv_overlay_current_profile) { "Current profile" }
        }
        postMessage(
            context,
            TvOverlayMessage(
                kind = TvOverlayEventKind.PROBE_FIRST_FAIL,
                severity = TvOverlaySeverity.WARNING,
                title = AppLanguage.string(context, R.string.tv_overlay_probe_issue_title, reason) {
                    "Connectivity issue ($reason)"
                },
                detail = "$activeName · $nextAction",
            ),
        )
    }

    fun notifyFailoverSwitching(
        context: Context,
        fromName: String?,
        toName: String?,
        reason: String,
    ) {
        val from = fromName?.ifBlank { null }
            ?: AppLanguage.string(context, R.string.tv_overlay_current_short) { "current" }
        val to = toName?.ifBlank { null }
            ?: AppLanguage.string(context, R.string.tv_overlay_backup_short) { "backup" }
        postMessage(
            context,
            TvOverlayMessage(
                kind = TvOverlayEventKind.FAILOVER_SWITCHING,
                severity = TvOverlaySeverity.WARNING,
                title = AppLanguage.string(context, R.string.tv_overlay_failover_switching_title, from, to) {
                    "Auto-failover: $from → $to"
                },
                detail = reason,
            ),
        )
    }

    fun notifyFailoverExhausted(context: Context, lastProfileName: String?) {
        val suffix = lastProfileName?.takeIf { it.isNotBlank() }?.let { " ($it)" }.orEmpty()
        postMessage(
            context,
            TvOverlayMessage(
                kind = TvOverlayEventKind.FAILOVER_EXHAUSTED,
                severity = TvOverlaySeverity.ERROR,
                title = AppLanguage.string(context, R.string.tv_overlay_failover_exhausted_title, suffix) {
                    "All backup profiles are unreachable$suffix"
                },
                detail = AppLanguage.string(context, R.string.tv_overlay_failover_exhausted_detail) {
                    "Open TunXBox to pick a working profile manually or update your subscription."
                },
            ),
        )
    }

    fun notifyRecovered(context: Context, profileName: String, latencyMs: Int) {
        val rtt = if (latencyMs > 0) {
            AppLanguage.string(context, R.string.tv_overlay_ms_suffix, latencyMs) { " · $latencyMs ms" }
        } else {
            ""
        }
        postMessage(
            context,
            TvOverlayMessage(
                kind = TvOverlayEventKind.RECOVERED,
                severity = TvOverlaySeverity.SUCCESS,
                title = AppLanguage.string(context, R.string.tv_overlay_recovered_title) {
                    "Connection restored"
                },
                detail = "${profileName.ifBlank { "VPN" }}$rtt",
            ),
        )
    }

    fun notifyHighLatency(context: Context, profileName: String, latencyMs: Int) {
        val activeName = profileName.ifBlank {
            AppLanguage.string(context, R.string.tv_overlay_current_profile) { "Current profile" }
        }
        postMessage(
            context,
            TvOverlayMessage(
                kind = TvOverlayEventKind.HIGH_LATENCY,
                severity = TvOverlaySeverity.WARNING,
                title = AppLanguage.string(context, R.string.tv_overlay_high_latency_title, latencyMs) {
                    "High VPN latency ($latencyMs ms)"
                },
                detail = AppLanguage.string(context, R.string.tv_overlay_high_latency_detail, activeName) {
                    "$activeName — video may buffer; try tuning ByeDPI or switching server."
                },
            ),
        )
    }

    fun notifyTrafficStall(context: Context, profileName: String) {
        val activeName = profileName.ifBlank {
            AppLanguage.string(context, R.string.tv_overlay_profile_generic) { "Profile" }
        }
        postMessage(
            context,
            TvOverlayMessage(
                kind = TvOverlayEventKind.SPEED_DEGRADED,
                severity = TvOverlaySeverity.WARNING,
                title = AppLanguage.string(context, R.string.tv_overlay_stall_title) {
                    "Data stream stalled"
                },
                detail = AppLanguage.string(context, R.string.tv_overlay_stall_detail, activeName) {
                    "$activeName: requests sent without response — probing channel."
                },
            ),
        )
    }

    fun notifyNetworkLost(context: Context) {
        postMessage(
            context,
            TvOverlayMessage(
                kind = TvOverlayEventKind.NETWORK_LOST,
                severity = TvOverlaySeverity.ERROR,
                title = AppLanguage.string(context, R.string.tv_overlay_net_lost_title) {
                    "Device network lost"
                },
                detail = AppLanguage.string(context, R.string.tv_overlay_net_lost_detail) {
                    "Wi-Fi or Ethernet disconnected — waiting for local network recovery."
                },
            ),
        )
    }

    fun notifyNetworkChanged(context: Context, interfaceName: String?, restoredFromLoss: Boolean) {
        val iface = interfaceName?.takeIf { it.isNotBlank() }
            ?: AppLanguage.string(context, R.string.tv_overlay_net_generic) { "network" }
        postMessage(
            context,
            TvOverlayMessage(
                kind = if (restoredFromLoss) TvOverlayEventKind.RECOVERED else TvOverlayEventKind.NETWORK_CHANGED,
                severity = if (restoredFromLoss) TvOverlaySeverity.SUCCESS else TvOverlaySeverity.INFO,
                title = if (restoredFromLoss) {
                    AppLanguage.string(context, R.string.tv_overlay_net_restored_title, iface) {
                        "Network restored ($iface)"
                    }
                } else {
                    AppLanguage.string(context, R.string.tv_overlay_net_changed_title, iface) {
                        "Network changed ($iface)"
                    }
                },
                detail = AppLanguage.string(context, R.string.tv_overlay_net_changed_detail) {
                    "Reconnecting active sessions over the new interface."
                },
            ),
        )
    }

    fun notifyCoreError(context: Context, profileName: String?, reason: String) {
        val prefix = profileName?.takeIf { it.isNotBlank() }?.let { "$it: " }.orEmpty()
        postMessage(
            context,
            TvOverlayMessage(
                kind = TvOverlayEventKind.CORE_ERROR,
                severity = TvOverlaySeverity.ERROR,
                title = AppLanguage.string(context, R.string.tv_overlay_core_error_title) {
                    "VPN / tunnel error"
                },
                detail = "$prefix$reason",
            ),
        )
    }

    fun postMessage(
        context: Context,
        message: TvOverlayMessage,
        bypassGate: Boolean = false,
    ) {
        val appContext = context.applicationContext ?: context
        val mode = TvOverlayPreferences.mode
        val now = SystemClock.elapsedRealtime()
        if (!bypassGate && !gate.shouldShow(mode, message, now)) return

        mainHandler.post {
            renderOnMain(appContext, message)
        }
    }

    private fun renderOnMain(appContext: Context, message: TvOverlayMessage) {
        val resolvedDurationMs = message.durationMs.takeIf { it > 0L } ?: TvOverlayPreferences.durationMs
        if (!TvOverlayPreferences.canDrawSystemOverlays(appContext)) {
            showFallbackToast(appContext, message, resolvedDurationMs)
            return
        }

        val wm = appContext.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        if (wm == null) {
            showFallbackToast(appContext, message, resolvedDurationMs)
            return
        }

        try {
            val view = ensureView(appContext)
            bindMessage(appContext, message)
            if (!view.isAttachedToWindow) {
                view.animate().withEndAction(null).cancel()
                view.alpha = 0f
                wm.addView(view, buildLayoutParams(appContext))
                view.animate().alpha(1f).setDuration(180L).start()
            } else {
                view.animate().withEndAction(null).cancel()
                view.alpha = 1f
            }
            scheduleDismiss(wm, view, resolvedDurationMs)
        } catch (t: Throwable) {
            Logs.w("TvStatusOverlayManager overlay failed: ${t.message}")
            cleanupViewImmediate(wm)
            showFallbackToast(appContext, message, resolvedDurationMs)
        }
    }

    private fun showFallbackToast(context: Context, message: TvOverlayMessage, durationMs: Long) {
        showToastForDuration(context, "TunXBox · ${message.title}: ${message.detail}", durationMs)
    }

    private fun showToastForDuration(context: Context, text: String, durationMs: Long) {
        runCatching {
            toastContinuationRunnable?.let { mainHandler.removeCallbacks(it) }
            toastContinuationRunnable = null
            activeToast?.cancel()
            val boundedMs = durationMs.coerceIn(1_500L, 15_000L)
            val flag = if (boundedMs <= 2_500L) Toast.LENGTH_SHORT else Toast.LENGTH_LONG
            activeToast = Toast.makeText(context, text, flag).also { it.show() }
            if (boundedMs > 4_000L) {
                val endAt = SystemClock.elapsedRealtime() + boundedMs
                val repeater = object : Runnable {
                    override fun run() {
                        val remaining = endAt - SystemClock.elapsedRealtime()
                        if (remaining <= 800L) {
                            toastContinuationRunnable = null
                            return
                        }
                        runCatching {
                            activeToast?.cancel()
                            val nextFlag = if (remaining <= 2_500L) Toast.LENGTH_SHORT else Toast.LENGTH_LONG
                            activeToast = Toast.makeText(context, text, nextFlag).also { it.show() }
                        }
                        if (remaining > 3_500L) {
                            mainHandler.postDelayed(this, 3_200L)
                        } else {
                            toastContinuationRunnable = null
                        }
                    }
                }
                toastContinuationRunnable = repeater
                mainHandler.postDelayed(repeater, 3_200L)
            }
        }
    }

    private fun ensureView(context: Context): LinearLayout {
        rootView?.let { return it }
        val density = context.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density).toInt()

        val card = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(14).toFloat()
                setColor(Color.argb(235, 15, 23, 42))
                setStroke(dp(1), Color.argb(64, 148, 163, 184))
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                elevation = dp(10).toFloat()
            }
            setPadding(0, dp(10), dp(16), dp(10))
        }

        val accent = View(context).apply {
            layoutParams = LinearLayout.LayoutParams(dp(5), dp(38)).apply {
                marginStart = dp(10)
                marginEnd = dp(12)
            }
        }
        val badge = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(dp(26), LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dp(10)
            }
        }
        val textCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val title = TextView(context).apply {
            setTextColor(Color.rgb(248, 250, 252))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val detail = TextView(context).apply {
            setTextColor(Color.rgb(203, 213, 225))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = dp(2)
            }
        }
        textCol.addView(title)
        textCol.addView(detail)
        card.addView(accent)
        card.addView(badge)
        card.addView(textCol)

        rootView = card
        accentBar = accent
        badgeView = badge
        titleView = title
        detailView = detail
        return card
    }

    private fun bindMessage(context: Context, message: TvOverlayMessage) {
        val color = when (message.severity) {
            TvOverlaySeverity.SUCCESS -> Color.rgb(74, 222, 128)
            TvOverlaySeverity.WARNING -> Color.rgb(251, 191, 36)
            TvOverlaySeverity.ERROR -> Color.rgb(248, 113, 113)
            TvOverlaySeverity.INFO -> Color.rgb(56, 189, 248)
        }
        val symbol = when (message.severity) {
            TvOverlaySeverity.SUCCESS -> "●"
            TvOverlaySeverity.WARNING -> "▲"
            TvOverlaySeverity.ERROR -> "!"
            TvOverlaySeverity.INFO -> "i"
        }
        val density = context.resources.displayMetrics.density
        accentBar?.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 3f * density
            setColor(color)
        }
        badgeView?.setTextColor(color)
        badgeView?.text = symbol
        titleView?.text = message.title
        detailView?.text = message.detail
        detailView?.visibility = if (message.detail.isBlank()) View.GONE else View.VISIBLE
    }

    private fun buildLayoutParams(context: Context): WindowManager.LayoutParams {
        val dm = context.resources.displayMetrics
        val density = dm.density
        val maxWidth = minOf((dm.widthPixels - (48 * density).toInt()).coerceAtLeast((280 * density).toInt()), (600 * density).toInt())
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }
        return WindowManager.LayoutParams(
            maxWidth,
            WindowManager.LayoutParams.WRAP_CONTENT,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = (32 * density).toInt()
        }
    }

    private fun scheduleDismiss(wm: WindowManager, view: LinearLayout, durationMs: Long) {
        dismissRunnable?.let { mainHandler.removeCallbacks(it) }
        val r = Runnable {
            if (!view.isAttachedToWindow) return@Runnable
            view.animate()
                .alpha(0f)
                .setDuration(220L)
                .withEndAction { cleanupViewImmediate(wm) }
                .start()
        }
        dismissRunnable = r
        mainHandler.postDelayed(r, durationMs.coerceIn(1_500L, 30_000L))
    }

    private fun cleanupViewImmediate(wm: WindowManager?) {
        dismissRunnable?.let { mainHandler.removeCallbacks(it) }
        dismissRunnable = null
        val view = rootView ?: return
        runCatching {
            if (view.isAttachedToWindow) wm?.removeViewImmediate(view)
        }
        rootView = null
        accentBar = null
        badgeView = null
        titleView = null
        detailView = null
    }
}
