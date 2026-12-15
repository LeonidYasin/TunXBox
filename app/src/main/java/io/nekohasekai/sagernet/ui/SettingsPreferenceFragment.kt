package io.nekohasekai.sagernet.ui

import android.annotation.SuppressLint
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import androidx.core.app.ActivityCompat
import androidx.preference.*
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import io.nekohasekai.sagernet.Key
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.bg.RuProtectionManager
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.preference.EditTextPreferenceModifiers
import io.nekohasekai.sagernet.ktx.*
import io.nekohasekai.sagernet.utils.AppLanguage
import io.nekohasekai.sagernet.utils.Theme
import moe.matsuri.nb4a.ui.*

class SettingsPreferenceFragment : PreferenceFragmentCompat() {

    private lateinit var isProxyApps: SwitchPreference

    private lateinit var globalCustomConfig: EditConfigPreference


    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        listView.layoutManager = FixedLinearLayoutManager(listView)
    }

    @SuppressLint("RestrictedApi")
    override fun onCreateAdapter(preferenceScreen: PreferenceScreen): RecyclerView.Adapter<*> {
        return object : PreferenceGroupAdapter(preferenceScreen) {
            override fun onBindViewHolder(holder: PreferenceViewHolder, position: Int) {
                super.onBindViewHolder(holder, position)
                val pref = getItem(position) ?: return
                if (pref.key == Key.LOG_LEVEL ||
                    pref is LongClickListPreference ||
                    pref is LongClickMenuPreference ||
                    pref is LongClickSwitchPreference
                ) {
                    return
                }
                val itemView = holder.itemView
                if (SettingsHelpCatalog.findByKey(pref.key) != null) {
                    itemView.isLongClickable = true
                    itemView.setTag(R.id.remote_row_actions) { itemView.performLongClick(); Unit }
                    itemView.setOnLongClickListener {
                        if (!isAdded) return@setOnLongClickListener false
                        SetupWizardUi.showSettingHelpDialog(requireActivity(), pref.key) {
                            SetupWizardUi.openMainWizardDialog(requireActivity()) { reloadFromWizard() }
                        }
                        true
                    }
                } else {
                    itemView.setOnLongClickListener(null)
                    itemView.isLongClickable = false
                    itemView.setTag(R.id.remote_row_actions, null)
                }
            }
        }
    }

    fun reloadFromWizard() {
        if (!isAdded || context == null) return
        preferenceScreen?.removeAll()
        onCreatePreferences(null, null)
    }

    private fun addWizardAndHelpHeader() {
        val ctx = requireContext()
        val wizardCategory = PreferenceCategory(ctx).apply {
            order = -100
            setTitle(R.string.setup_wizard_category_title)
        }
        preferenceScreen.addPreference(wizardCategory)

        val wizardPref = Preference(ctx).apply {
            order = -99
            setIcon(R.drawable.baseline_construction_24)
            setTitle(R.string.setup_wizard_pref_title)
            setSummary(
                if (DataStore.setupWizardCompleted) {
                    R.string.setup_wizard_pref_summary
                } else {
                    R.string.setup_wizard_nudge_badge
                },
            )
            setOnPreferenceClickListener {
                SetupWizardUi.openMainWizardDialog(requireActivity()) { reloadFromWizard() }
                true
            }
        }
        wizardCategory.addPreference(wizardPref)

        val helpPref = Preference(ctx).apply {
            order = -98
            setIcon(R.drawable.ic_baseline_info_24)
            setTitle(R.string.settings_help_catalog_title)
            setSummary(R.string.settings_help_catalog_summary)
            setOnPreferenceClickListener {
                SetupWizardUi.showSettingsHelpCatalogDialog(requireActivity()) {
                    SetupWizardUi.openMainWizardDialog(requireActivity()) { reloadFromWizard() }
                }
                true
            }
        }
        wizardCategory.addPreference(helpPref)
    }

    private val reloadListener = Preference.OnPreferenceChangeListener { _, _ ->
        needReload()
        true
    }

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        preferenceManager.preferenceDataStore = DataStore.configurationStore
        DataStore.initGlobal()
        addPreferencesFromResource(R.xml.global_preferences)
        addWizardAndHelpHeader()

        val appTheme = findPreference<ColorPickerPreference>(Key.APP_THEME)!!
        appTheme.setOnPreferenceChangeListener { _, newTheme ->
            if (DataStore.serviceState.started) {
                SagerNet.reloadService()
            }
            val theme = Theme.getTheme(newTheme as Int)
            app.setTheme(theme)
            requireActivity().apply {
                setTheme(theme)
                ActivityCompat.recreate(this)
            }
            true
        }

        val nightTheme = findPreference<SimpleMenuPreference>(Key.NIGHT_THEME)!!
        nightTheme.setOnPreferenceChangeListener { _, newTheme ->
            Theme.currentNightMode = (newTheme as String).toInt()
            Theme.applyNightTheme()
            true
        }

        val appLanguage = findPreference<SimpleMenuPreference>(Key.APP_LANGUAGE)
        appLanguage?.setOnPreferenceChangeListener { _, newValue ->
            val tag = (newValue as? String).orEmpty()
            AppLanguage.applyLanguageSelection(requireContext(), tag)
            // AppCompatDelegate.setApplicationLocales already recreates AppCompatActivity when changed.
            if (activity !is androidx.appcompat.app.AppCompatActivity) {
                ActivityCompat.recreate(requireActivity())
            }
            true
        }
        val mixedPort = findPreference<EditTextPreference>(Key.MIXED_PORT)!!
        val serviceMode = findPreference<Preference>(Key.SERVICE_MODE)!!
        val allowAccess = findPreference<Preference>(Key.ALLOW_ACCESS)!!
        val appendHttpProxy = findPreference<SwitchPreference>(Key.APPEND_HTTP_PROXY)!!

        val showDirectSpeed = findPreference<SwitchPreference>(Key.SHOW_DIRECT_SPEED)!!
        val ipv6Mode = findPreference<Preference>(Key.IPV6_MODE)!!
        val trafficSniffing = findPreference<Preference>(Key.TRAFFIC_SNIFFING)!!

        val bypassLan = findPreference<SwitchPreference>(Key.BYPASS_LAN)!!
        val bypassLanInCore = findPreference<SwitchPreference>(Key.BYPASS_LAN_IN_CORE)!!

        val remoteDns = findPreference<EditTextPreference>(Key.REMOTE_DNS)!!
        val directDns = findPreference<EditTextPreference>(Key.DIRECT_DNS)!!
        val enableDnsRouting = findPreference<SwitchPreference>(Key.ENABLE_DNS_ROUTING)!!
        val enableFakeDns = findPreference<SwitchPreference>(Key.ENABLE_FAKEDNS)!!

        val logLevel = findPreference<LongClickListPreference>(Key.LOG_LEVEL)!!
        val mtu = findPreference<MTUPreference>(Key.MTU)!!
        globalCustomConfig = findPreference(Key.GLOBAL_CUSTOM_CONFIG)!!
        globalCustomConfig.useConfigStore(Key.GLOBAL_CUSTOM_CONFIG)

        logLevel.dialogLayoutResource = R.layout.layout_loglevel_help
        logLevel.setOnPreferenceChangeListener { _, _ ->
            needRestart()
            true
        }
        logLevel.setOnLongClickListener {
            if (context == null) return@setOnLongClickListener true

            val view = EditText(context).apply {
                inputType = EditorInfo.TYPE_CLASS_NUMBER
                var size = DataStore.logBufSize
                if (size == 0) size = 50
                setText(size.toString())
            }

            MaterialAlertDialogBuilder(requireContext()).setTitle("Log buffer size (kb)")
                .setView(view)
                .setPositiveButton(android.R.string.ok) { _, _ ->
                    DataStore.logBufSize = view.text.toString().toInt()
                    if (DataStore.logBufSize <= 0) DataStore.logBufSize = 50
                    needRestart()
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
            true
        }

        mixedPort.setOnBindEditTextListener(EditTextPreferenceModifiers.Port)

        val metedNetwork = findPreference<Preference>(Key.METERED_NETWORK)!!
        if (Build.VERSION.SDK_INT < 28) {
            metedNetwork.remove()
        }
        isProxyApps = findPreference(Key.PROXY_APPS)!!
        isProxyApps.setOnPreferenceChangeListener { _, newValue ->
            startActivity(Intent(activity, AppManagerActivity::class.java))
            if (newValue as Boolean) DataStore.dirty = true
            newValue
        }

        val profileTrafficStatistics =
            findPreference<SwitchPreference>(Key.PROFILE_TRAFFIC_STATISTICS)!!
        val speedInterval = findPreference<SimpleMenuPreference>(Key.SPEED_INTERVAL)!!
        profileTrafficStatistics.isEnabled = speedInterval.value.toString() != "0"
        speedInterval.setOnPreferenceChangeListener { _, newValue ->
            profileTrafficStatistics.isEnabled = newValue.toString() != "0"
            needReload()
            true
        }

        serviceMode.setOnPreferenceChangeListener { _, _ ->
            if (DataStore.serviceState.started) SagerNet.stopService()
            true
        }

        val tunImplementation = findPreference<SimpleMenuPreference>(Key.TUN_IMPLEMENTATION)!!
        val resolveDestination = findPreference<SwitchPreference>(Key.RESOLVE_DESTINATION)!!
        val acquireWakeLock = findPreference<SwitchPreference>(Key.ACQUIRE_WAKE_LOCK)!!
        val enableClashAPI = findPreference<SwitchPreference>(Key.ENABLE_CLASH_API)!!
        val ruProtection = findPreference<SwitchPreference>(Key.RU_PROTECTION)
        ruProtection?.setOnPreferenceChangeListener { _, newValue ->
            val enabled = newValue as Boolean
            runOnDefaultDispatcher {
                RuProtectionManager.setEnabled(enabled, requireContext(), reloadIfRunning = false)
                onMainDispatcher {
                    if (::isProxyApps.isInitialized) {
                        isProxyApps.isChecked = DataStore.proxyApps
                    }
                    needReload()
                }
            }
            true
        }
        val globalExitProxyEnabled = findPreference<SwitchPreference>(Key.GLOBAL_EXIT_PROXY_ENABLED)
        val globalExitProxySelect = findPreference<Preference>("globalExitProxySelect")
        globalExitProxySelect?.summary = RuExitAndMonitorUiHelper.formatExitVpsSummary(requireContext())
        globalExitProxyEnabled?.setOnPreferenceChangeListener { _, newValue ->
            val enabled = newValue as Boolean
            if (enabled && DataStore.globalExitProxy <= 0L) {
                RuExitAndMonitorUiHelper.openExitVpsDialog(requireActivity()) {
                    globalExitProxyEnabled.isChecked = DataStore.globalExitProxyEnabled
                    globalExitProxySelect?.summary = RuExitAndMonitorUiHelper.formatExitVpsSummary(requireContext())
                }
            } else {
                needReload()
            }
            globalExitProxySelect?.summary = RuExitAndMonitorUiHelper.formatExitVpsSummary(requireContext())
            true
        }
        globalExitProxySelect?.setOnPreferenceClickListener {
            RuExitAndMonitorUiHelper.openExitVpsDialog(requireActivity()) {
                globalExitProxyEnabled?.isChecked = DataStore.globalExitProxyEnabled
                it.summary = RuExitAndMonitorUiHelper.formatExitVpsSummary(requireContext())
            }
            true
        }
        findPreference<SwitchPreference>(Key.APP_MONITOR_ENABLED)?.onPreferenceChangeListener = reloadListener
        findPreference<Preference>("appMonitorOpen")?.setOnPreferenceClickListener {
            startActivity(Intent(requireContext(), AppMonitorActivity::class.java))
            true
        }
        enableClashAPI.setOnPreferenceChangeListener { _, newValue ->
            (activity as MainActivity?)?.refreshNavMenu(newValue as Boolean)
            needReload()
            true
        }

        mixedPort.onPreferenceChangeListener = Preference.OnPreferenceChangeListener { preference, newValue ->
            allowAccess.summary = lanAccessSummary(port = (newValue as? String)?.toIntOrNull() ?: DataStore.mixedPort)
            reloadListener.onPreferenceChange(preference, newValue)
        }
        appendHttpProxy.onPreferenceChangeListener = reloadListener
        showDirectSpeed.onPreferenceChangeListener = reloadListener
        trafficSniffing.onPreferenceChangeListener = reloadListener
        bypassLan.onPreferenceChangeListener = reloadListener
        bypassLanInCore.onPreferenceChangeListener = reloadListener
        mtu.onPreferenceChangeListener = reloadListener

        enableFakeDns.onPreferenceChangeListener = reloadListener
        remoteDns.onPreferenceChangeListener = reloadListener
        directDns.onPreferenceChangeListener = reloadListener
        enableDnsRouting.onPreferenceChangeListener = reloadListener

        ipv6Mode.onPreferenceChangeListener = reloadListener
        allowAccess.summary = lanAccessSummary()
        allowAccess.onPreferenceChangeListener = Preference.OnPreferenceChangeListener { preference, newValue ->
            preference.summary = lanAccessSummary(enabled = newValue == true)
            reloadListener.onPreferenceChange(preference, newValue)
        }

        resolveDestination.onPreferenceChangeListener = reloadListener
        tunImplementation.onPreferenceChangeListener = reloadListener
        acquireWakeLock.onPreferenceChangeListener = reloadListener
        globalCustomConfig.onPreferenceChangeListener = reloadListener
    }

    override fun onResume() {
        super.onResume()

        findPreference<SwitchPreference>(Key.RU_PROTECTION)?.isChecked = DataStore.ruProtection
        findPreference<SwitchPreference>(Key.GLOBAL_EXIT_PROXY_ENABLED)?.isChecked = DataStore.globalExitProxyEnabled
        findPreference<Preference>("globalExitProxySelect")?.summary = RuExitAndMonitorUiHelper.formatExitVpsSummary(requireContext())
        findPreference<SwitchPreference>(Key.APP_MONITOR_ENABLED)?.isChecked = DataStore.appMonitorEnabled
        findPreference<SwitchPreference>(Key.APP_MONITOR_AUTO_EXCLUDE_RU)?.isChecked = DataStore.appMonitorAutoExcludeRu
        if (::isProxyApps.isInitialized) {
            isProxyApps.isChecked = DataStore.proxyApps
        }
        if (::globalCustomConfig.isInitialized) {
            globalCustomConfig.notifyChanged()
        }
        // The LAN address changes with Wi-Fi/Ethernet; never leave a stale one in the summary.
        findPreference<Preference>(Key.ALLOW_ACCESS)?.summary = lanAccessSummary()
    }

    /**
     * Every `host:port` other devices may enter while "Allow connections from the LAN" is on.
     * The app cannot know which network a client reaches (Wi-Fi hotspot over mobile data,
     * Ethernet, tethering), so all non-loopback addresses are listed instead of guessing one.
     */
    private fun lanAccessSummary(
        enabled: Boolean = DataStore.allowAccess,
        port: Int = DataStore.mixedPort,
    ): CharSequence {
        if (!enabled) return getString(R.string.allow_access_sum)
        val addresses = LanProxyAddress.find().mapNotNull { entry -> LanProxyAddress.format(entry.host, port) }
        if (addresses.isEmpty()) return getString(R.string.allow_access_no_lan_address)
        return getString(R.string.allow_access_lan_address, addresses.joinToString(", "))
    }

}