package io.nekohasekai.sagernet.ui

import android.os.Bundle
import android.text.format.DateFormat
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.switchmaterial.SwitchMaterial
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.bg.AppTelemetryJournal
import io.nekohasekai.sagernet.bg.AppTelemetryPolicy
import io.nekohasekai.sagernet.bg.RuProtectionManager
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.ktx.onMainDispatcher
import io.nekohasekai.sagernet.ktx.runOnDefaultDispatcher
import java.util.Date

/**
 * Shared Phone & D-pad / Android TV screen displaying real-time audited per-app network activity,
 * STUN/DoH/LAN probes, RU telemetry, and 1-tap VPN exclusion controls.
 */
class AppMonitorActivity : ThemedActivity() {

    private var showEventsTab = false
    private lateinit var listContainer: LinearLayout
    private lateinit var appsTabBtn: MaterialButton
    private lateinit var eventsTabBtn: MaterialButton

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val dp = resources.displayMetrics.density
        val pad = (14 * dp).toInt()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }

        val toolbar = MaterialToolbar(this).apply {
            setTitle(R.string.app_monitor_title)
            setNavigationIcon(R.drawable.ic_navigation_close)
            setNavigationOnClickListener { finish() }
        }
        root.addView(toolbar)

        val controls = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, (8 * dp).toInt(), pad, (8 * dp).toInt())
        }

        val collectSwitch = SwitchMaterial(this).apply {
            text = getString(R.string.app_monitor_collect_switch)
            isChecked = DataStore.appMonitorEnabled
            isFocusable = true
            setOnCheckedChangeListener { _, isChecked ->
                DataStore.appMonitorEnabled = isChecked
            }
        }
        controls.addView(collectSwitch)

        val autoPromoteSwitch = SwitchMaterial(this).apply {
            text = getString(R.string.app_monitor_auto_promote_switch)
            isChecked = DataStore.appMonitorAutoExcludeRu
            isFocusable = true
            setOnCheckedChangeListener { _, isChecked ->
                DataStore.appMonitorAutoExcludeRu = isChecked
            }
        }
        controls.addView(autoPromoteSwitch)

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, (6 * dp).toInt(), 0, 0)
        }
        appsTabBtn = MaterialButton(this).apply {
            isAllCaps = false
            isFocusable = true
            setOnClickListener {
                showEventsTab = false
                reloadSnapshot()
            }
        }
        eventsTabBtn = MaterialButton(this).apply {
            isAllCaps = false
            isFocusable = true
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { marginStart = (6 * dp).toInt() }
            setOnClickListener {
                showEventsTab = true
                reloadSnapshot()
            }
        }
        val refreshBtn = MaterialButton(this).apply {
            text = getString(R.string.app_monitor_refresh)
            isAllCaps = false
            isFocusable = true
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { marginStart = (6 * dp).toInt() }
            setOnClickListener { reloadSnapshot() }
        }
        val clearBtn = MaterialButton(this).apply {
            text = getString(R.string.app_monitor_clear)
            isAllCaps = false
            isFocusable = true
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { marginStart = (6 * dp).toInt() }
            setOnClickListener {
                runOnDefaultDispatcher {
                    AppTelemetryJournal.clear(this@AppMonitorActivity)
                    onMainDispatcher { reloadSnapshot() }
                }
            }
        }
        btnRow.addView(appsTabBtn)
        btnRow.addView(eventsTabBtn)
        btnRow.addView(refreshBtn)
        btnRow.addView(clearBtn)
        controls.addView(btnRow)
        root.addView(controls)

        listContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, 0, pad, pad)
        }
        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f,
            )
            addView(listContainer)
        }
        root.addView(scroll)
        setContentView(root)
        reloadSnapshot()
    }

    override fun onResume() {
        super.onResume()
        reloadSnapshot()
    }

    private fun reloadSnapshot() {
        runOnDefaultDispatcher {
            val snap = AppTelemetryJournal.readSnapshot(this@AppMonitorActivity)
            onMainDispatcher {
                if (!isFinishing && !isDestroyed) {
                    renderSnapshot(snap)
                }
            }
        }
    }

    private fun renderSnapshot(snap: AppTelemetryJournal.Snapshot) {
        appsTabBtn.text = getString(R.string.app_monitor_tab_apps, snap.apps.size)
        eventsTabBtn.text = getString(R.string.app_monitor_tab_events, snap.events.size)
        appsTabBtn.alpha = if (!showEventsTab) 1f else 0.65f
        eventsTabBtn.alpha = if (showEventsTab) 1f else 0.65f

        listContainer.removeAllViews()
        val dp = resources.displayMetrics.density
        val fmt = DateFormat.getTimeFormat(this)

        if (!showEventsTab) {
            if (snap.apps.isEmpty()) {
                listContainer.addView(TextView(this).apply {
                    setText(R.string.app_monitor_empty)
                    setPadding(0, (16 * dp).toInt(), 0, 0)
                })
                return
            }
            for (app in snap.apps) {
                val card = MaterialCardView(this).apply {
                    isClickable = true
                    isFocusable = true
                    cardElevation = 2 * dp
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply { bottomMargin = (8 * dp).toInt() }
                }
                val inner = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    val p = (12 * dp).toInt()
                    setPadding(p, p, p, p)
                }
                val badges = buildList {
                    if (app.currentlyExcluded) add(getString(R.string.app_monitor_badge_excluded))
                    if (app.autoPromotedRu) add(getString(R.string.app_monitor_badge_auto_ru))
                    if (app.protectedGlobal) add(getString(R.string.app_monitor_badge_protected))
                }
                val titleText = if (badges.isEmpty()) {
                    "${app.appLabel} (${app.packageName})"
                } else {
                    "${app.appLabel} (${app.packageName}) · ${badges.joinToString(" · ")}"
                }
                inner.addView(TextView(this).apply {
                    text = titleText
                    textSize = 15f
                })
                inner.addView(TextView(this).apply {
                    text = getString(
                        R.string.app_monitor_app_stats_fmt,
                        app.totalConnections,
                        app.blockedCount,
                        app.stunCount,
                        app.dohCount,
                        app.multicastLanCount,
                        app.ipCheckCount,
                        app.ruTelemetryCount + app.directRuCount,
                    )
                    textSize = 13f
                    setPadding(0, (4 * dp).toInt(), 0, 0)
                })
                if (app.recentHosts.isNotEmpty()) {
                    inner.addView(TextView(this).apply {
                        text = app.recentHosts.take(4).joinToString(", ")
                        textSize = 12f
                        alpha = 0.8f
                        setPadding(0, (2 * dp).toInt(), 0, 0)
                    })
                }
                card.addView(inner)
                card.setOnClickListener { openAppDetailDialog(app) }
                listContainer.addView(card)
            }
        } else {
            if (snap.events.isEmpty()) {
                listContainer.addView(TextView(this).apply {
                    setText(R.string.app_monitor_empty)
                    setPadding(0, (16 * dp).toInt(), 0, 0)
                })
                return
            }
            for (ev in snap.events.take(150)) {
                val timeStr = fmt.format(Date(ev.timestampMs))
                val line = "$timeStr · ${ev.appLabel} (${ev.packageName})\n" +
                    "${categoryLabel(ev.category)} [${actionLabel(ev.actionTaken)}] · ${ev.protocol.uppercase()} -> ${ev.destHost}:${ev.destPort}"
                listContainer.addView(TextView(this).apply {
                    text = line
                    textSize = 13f
                    setPadding(0, (6 * dp).toInt(), 0, (6 * dp).toInt())
                })
            }
        }
    }

    private fun openAppDetailDialog(appSummary: AppTelemetryJournal.AppSummary) {
        val hostsBlock = if (appSummary.recentHosts.isEmpty()) "—" else appSummary.recentHosts.joinToString("\n")
        val body = buildString {
            appendLine(appSummary.packageName)
            appendLine()
            appendLine(
                getString(
                    R.string.app_monitor_app_stats_fmt,
                    appSummary.totalConnections,
                    appSummary.blockedCount,
                    appSummary.stunCount,
                    appSummary.dohCount,
                    appSummary.multicastLanCount,
                    appSummary.ipCheckCount,
                    appSummary.ruTelemetryCount + appSummary.directRuCount,
                )
            )
            appendLine()
            append(hostsBlock)
        }
        val toggleLabel = if (appSummary.currentlyExcluded) {
            R.string.app_monitor_include_btn
        } else {
            R.string.app_monitor_exclude_btn
        }
        AlertDialog.Builder(this)
            .setTitle(appSummary.appLabel)
            .setMessage(body)
            .setPositiveButton(toggleLabel) { _, _ ->
                val targetExcluded = !appSummary.currentlyExcluded
                runOnDefaultDispatcher {
                    RuProtectionManager.setAppExcludedManually(
                        packageName = appSummary.packageName,
                        excluded = targetExcluded,
                        context = this@AppMonitorActivity,
                        reloadIfRunning = true,
                    )
                    onMainDispatcher {
                        Toast.makeText(
                            this@AppMonitorActivity,
                            getString(
                                if (targetExcluded) R.string.app_monitor_excluded_done else R.string.app_monitor_included_done,
                                appSummary.appLabel,
                            ),
                            Toast.LENGTH_SHORT,
                        ).show()
                        reloadSnapshot()
                    }
                }
            }
            .setNegativeButton(android.R.string.ok, null)
            .show()
    }

    private fun categoryLabel(c: AppTelemetryPolicy.ProbeCategory): String = when (c) {
        AppTelemetryPolicy.ProbeCategory.STUN_IP_PROBE -> getString(R.string.app_monitor_cat_stun)
        AppTelemetryPolicy.ProbeCategory.DOH_BYPASS -> getString(R.string.app_monitor_cat_doh)
        AppTelemetryPolicy.ProbeCategory.MULTICAST_LAN_SCAN -> getString(R.string.app_monitor_cat_mcast)
        AppTelemetryPolicy.ProbeCategory.IP_CHECKER -> getString(R.string.app_monitor_cat_ipcheck)
        AppTelemetryPolicy.ProbeCategory.RU_TELEMETRY_ANTIFRAUD -> getString(R.string.app_monitor_cat_rutel)
        AppTelemetryPolicy.ProbeCategory.RU_DIRECT_HOST -> getString(R.string.app_monitor_cat_rudirect)
        AppTelemetryPolicy.ProbeCategory.TUNNEL_GENERAL -> getString(R.string.app_monitor_cat_tunnel)
    }

    private fun actionLabel(a: AppTelemetryPolicy.ActionTaken): String = when (a) {
        AppTelemetryPolicy.ActionTaken.BLOCKED -> getString(R.string.app_monitor_act_blocked)
        AppTelemetryPolicy.ActionTaken.DIRECT_RU -> getString(R.string.app_monitor_act_direct)
        AppTelemetryPolicy.ActionTaken.TUNNELED -> getString(R.string.app_monitor_act_tunnel)
    }
}
