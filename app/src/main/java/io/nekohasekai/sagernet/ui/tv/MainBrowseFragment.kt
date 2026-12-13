package io.nekohasekai.sagernet.ui.tv

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.RemoteException
import android.os.SystemClock
import android.view.View
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ListView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import android.app.AlertDialog
import androidx.leanback.app.BrowseSupportFragment
import androidx.leanback.widget.*
import androidx.lifecycle.lifecycleScope
import io.nekohasekai.sagernet.*
import io.nekohasekai.sagernet.aidl.ISagerNetService
import io.nekohasekai.sagernet.aidl.TrafficData
import io.nekohasekai.sagernet.bg.BaseService
import io.nekohasekai.sagernet.bg.SagerConnection
import io.nekohasekai.sagernet.database.*
import io.nekohasekai.sagernet.group.GroupUpdater
import io.nekohasekai.sagernet.ui.LanProxyAddress
import io.nekohasekai.sagernet.ui.MainActivity
import io.nekohasekai.sagernet.ui.VpnRequestActivity
import io.nekohasekai.sagernet.ui.profile.*
import io.nekohasekai.sagernet.widget.QRCodeDialog
import kotlinx.coroutines.*
import kotlin.coroutines.resume

/** A remote-first screen. Stable adapter identities keep focus through service/DB updates. */
class MainBrowseFragment : BrowseSupportFragment() {
    private lateinit var actionsAdapter: ArrayObjectAdapter
    private lateinit var rowAdapter: ArrayObjectAdapter
    private val groupAdapters=linkedMapOf<Long,ArrayObjectAdapter>()
    private var groupProfiles=emptyMap<Long,List<TvProfileCard>>()
    private lateinit var connectionAdapter: ArrayObjectAdapter
    private var stats = io.nekohasekai.sagernet.aidl.SpeedDisplayData()
    private var statsAt = 0L
    private var healthJob: Job? = null
    private var health = ""
    private val healthSession=TvHealthSession()
    private var healthResult: io.nekohasekai.sagernet.group.ConnectionTestResult?=null
    private var serviceEpoch=0L
    private var testJob: Job? = null
    private var extendedJob: Job?=null
    private var extendedProbe: suspend (android.content.Context,ProxyEntity,suspend (String)->Unit)->io.nekohasekai.sagernet.ui.diagnostics.ExtendedConnectionDiagnostics.Report = {context,profile,progress->io.nekohasekai.sagernet.ui.diagnostics.ExtendedConnectionDiagnostics.run(context,profile,progress)}
    private var extendedReport: io.nekohasekai.sagernet.ui.diagnostics.ExtendedConnectionDiagnostics.Report?=null
    private var qualityByProfile=emptyMap<Long,TvQualityResult>()
    private var qualityUrlProbe: suspend (ProxyEntity)->Int = {TvDiagnostics.url(it)}
    /** Instrumentation supplies a fresh worker so a cancelled probe cannot block fixture ranking. */
    private var qualityWorkerOverride: io.nekohasekai.sagernet.group.BoundedConnectionCheck? = null
    private var qualityTcpProbe: suspend (ProxyEntity)->Int = {TvDiagnostics.tcp(it)}
    private lateinit var toolsAdapter: ArrayObjectAdapter
    private lateinit var operationsAdapter: ArrayObjectAdapter
    private var checkStartedAt=0L
    private var checkProgress: android.widget.TextView?=null
    private var checkDialog: AlertDialog?=null
    private var phase = TvVpnPhase.IDLE
    private var serviceReady = false
    private var profiles = emptyList<TvProfileCard>()
    private var groups = emptyList<ProxyGroup>()
    private var selectedName = ""
    private var activeName = ""
    private var loadJob: Job? = null
    private var subscriptionJob: Job? = null
    private var updateDeclined = false
    private var updateFailureShown = false
    private var dialog: AlertDialog? = null
    private var focusedRow = ROW_ACTIONS
    private var focusedId = TOGGLE
    private var restoreAfterLoad = true
    private var lastCommand = -750L
    private var pendingAutoUpdateInstall = false
    private var explicitQualityProgress: ProfileQualityMonitorProgress? = null
    private val autoUpdateListener: (io.nekohasekai.sagernet.ui.update.AutoUpdateSnapshot) -> Unit = {
        view?.post { if (view != null && isAdded) refreshCards() }
    }
    private val qualityMonitorListener: (ProfileQualityMonitorProgress?) -> Unit = { progress ->
        view?.post {
            if (view != null && isAdded) {
                refreshCards()
                if (progress == null) requestSnapshot()
            }
        }
    }
    private val autoUpdateReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: android.content.Context?, intent: Intent?) {
            if (view != null && isAdded) {
                refreshCards()
                if (intent?.action == ProfileQualityBackgroundManager.ACTION_PROGRESS &&
                    ProfileQualityBackgroundManager.currentProgress == null
                ) {
                    requestSnapshot()
                }
            }
        }
    }
    private val connection = SagerConnection(SagerConnection.CONNECTION_ID_MAIN_ACTIVITY_FOREGROUND, true)

    companion object {
        private const val ROW_ACTIONS = 0L
        private const val ROW_TOOLS = 2L
        private const val ROW_OPERATIONS = 4L
        private const val TOGGLE = 1L
        private const val GROUPS = 2L
        private const val ADD_PROFILE = 3L
        private const val PROFILE_ACTIONS = 4L
        private const val UPDATE = 5L
        private const val MORE = 6L
        private const val PHONE_MODE = 7L
        private const val STATUS = 8L
        private const val FULL_TOOLS = 10L
        private const val HOME = 11L
        private const val YOUTUBE = 12L
        private const val RESTART_APP = 13L
        private const val CLOSE_APP = 14L
        private const val SUBSCRIPTION_DIAGNOSTICS = 15L
        private const val DIAGNOSTICS = 16L
        private const val APP_UPDATE = 17L
        private const val AUTO_FAILOVER = 18L
        private const val LAN_PROXY = 19L
        private const val YOUTUBE_RESTART = 20L
        private const val TV_OVERLAY = 21L
        private const val BYEDPI_STANDALONE = 22L
        private const val CLI_CONSOLE = 23L
        private const val RU_PROTECTION = 24L
        private const val EXIT_VPS = 25L
        private const val APP_MONITOR = 26L
        // Replaced by instrumentation before a fixture ranking. A cancelled screen must not
        // leave its unfinished probe occupying the next explicit test in the same process.
        internal var qualityWorker=io.nekohasekai.sagernet.group.BoundedConnectionCheck()
        private const val ROW_CONNECTION = 3L
    }

    private val diff = TvRowDiff
    private fun itemId(item: Any?)=TvGroupRows.focus(item)
    private fun toast(message: String) { if (isAdded && view != null) TvStatusOverlayManager.showAppToast(requireContext(), message) }
    private fun toast(resource: Int) = toast(getString(resource))
    private fun launchWork(work: suspend () -> Unit) { launchWorkJob(work) }
    // Failover must be revocable: turning the mode off cancels a switch that is still waiting out
    // the cooldown instead of letting it run after the setting is already off.
    private fun launchWorkJob(work: suspend () -> Unit): Job? {
        if (view == null) return null
        return viewLifecycleOwner.lifecycleScope.launch {
            try { work() } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { toast(R.string.tv_operation_failed) }
        }
    }

    private val connectionCallback = object : SagerConnection.Callback {
        override fun cbSpeedUpdate(stats: io.nekohasekai.sagernet.aidl.SpeedDisplayData) {
            updateTraffic(stats)
        }
        override fun cbTrafficUpdate(data: TrafficData) { launchWork { withContext(Dispatchers.IO) { ProfileManager.postUpdate(data) } } }
        override fun cbSelectorUpdate(id: Long) { DataStore.selectedProxy = id; requestSnapshot() }
        override fun cbConnectionTestResult(encodedResult: String) {
            val result = io.nekohasekai.sagernet.group.ConnectionTestResult.decode(encodedResult) ?: return
            if (view != null && isAdded && phase == TvVpnPhase.CONNECTED && result.profileId == activeProfileId()) {
                healthResult = result
                io.nekohasekai.sagernet.group.ConnectionTestPresentation.save(result)
                health = io.nekohasekai.sagernet.group.ConnectionTestPresentation.summary(requireContext(), result)
                refreshConnectionCards()
            }
        }
        override fun stateChanged(state: BaseService.State, profileName: String?, msg: String?) {
            serviceReady = true
            updateService(state, profileName, msg)
        }
        override fun onServiceConnected(service: ISagerNetService) {
            try {
                serviceReady = true
                updateService(BaseService.State.values()[service.state], service.profileName)
            } catch (_: RemoteException) { onServiceDisconnected() }
        }
        override fun onServiceDisconnected() { serviceReady = false; updateService(BaseService.State.Idle) }
        override fun onBinderDied() {
            serviceReady = false
            activity?.let { connection.disconnect(it); connection.connect(it, this) }
            refreshCards()
        }
        override fun missingPlugin(profileName: String, pluginName: String) {
            showConnectionDiagnostics()
        }
    }
    private fun updateService(state: BaseService.State, name: String? = null, message: String? = null) {
        DataStore.serviceState = state
        val previousPhase = phase
        phase = TvVpnPhase.fromServiceName(state.name)
        if (phase != previousPhase || name != null && name != activeName) { serviceEpoch++;healthJob?.cancel();extendedJob?.cancel();extendedReport=null;health="";healthResult=null }
        if (phase in setOf(TvVpnPhase.IDLE, TvVpnPhase.STOPPED)) { stats = io.nekohasekai.sagernet.aidl.SpeedDisplayData(); statsAt = 0L; activeName = ""; health = "" }
        if (name != null && phase !in setOf(TvVpnPhase.IDLE, TvVpnPhase.STOPPED)) activeName = name
        refreshCards()
        maybeAutoCheck()
        if (message != null) {
            val saved=io.nekohasekai.sagernet.ui.diagnostics.ConnectionDiagnosticJournal.read(DataStore.selectedProxy)?.takeIf {it.category!=null&&it.stage!=io.nekohasekai.sagernet.ui.diagnostics.DiagnosticStage.URL_TEST}
            if(saved==null)io.nekohasekai.sagernet.ui.diagnostics.ConnectionDiagnosticJournal.write(
                io.nekohasekai.sagernet.ui.diagnostics.ConnectionDiagnostic(DataStore.selectedProxy,System.currentTimeMillis(),
                    io.nekohasekai.sagernet.ui.diagnostics.DiagnosticStage.STARTUP,
                    io.nekohasekai.sagernet.group.SubscriptionFailureCategory.fromMessage(message)))
            // A connection error must never take the screen. Auto-switching runs in the
            // background, and even without it the failure is already visible on the status
            // tile; the diagnostics report stays one OK press away.
        }
    }

    private val profileListener = object : ProfileManager.Listener {
        override suspend fun onAdd(profile: ProxyEntity) { requestSnapshot() }
        override suspend fun onUpdated(data: TrafficData) { /* Traffic does not change card identity. */ }
        override suspend fun onUpdated(profile: ProxyEntity, noTraffic: Boolean) { requestSnapshot() }
        override suspend fun onRemoved(groupId: Long, profileId: Long) { requestSnapshot() }
    }
    private val groupListener = object : GroupManager.Listener {
        override suspend fun groupAdd(group: ProxyGroup) { requestSnapshot() }
        override suspend fun groupUpdated(group: ProxyGroup) { requestSnapshot() }
        override suspend fun groupRemoved(groupId: Long) { requestSnapshot() }
        override suspend fun groupUpdated(groupId: Long) { requestSnapshot() }
    }

    private val connect = registerForActivityResult(VpnRequestActivity.StartService()) {
        if (it) toast(R.string.vpn_permission_denied)
    }
    private val importFile = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) launchWork {
            val context = requireContext().applicationContext
            val count = withContext(Dispatchers.IO) {
                val text = context.contentResolver.openInputStream(uri)?.use { String(TransferProtocol.readLimited(it), Charsets.UTF_8) }
                    ?: error("Could not read file")
                TvProfileImporter.importProfiles(text)
            }
            toast(getString(R.string.tv_import_count, count)); requestSnapshot()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        headersState = HEADERS_DISABLED
        isHeadersTransitionOnBackEnabled = false
        focusedRow = savedInstanceState?.getLong("tv_focus_row", ROW_ACTIONS) ?: ROW_ACTIONS
        focusedId = savedInstanceState?.getLong("tv_focus_item", TOGGLE) ?: TOGGLE
        connection.connect(requireActivity(), connectionCallback)
    }
    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        brandColor = 0xFF0EA5E9.toInt()
        titleView?.findViewById<android.widget.TextView>(androidx.leanback.R.id.title_text)?.apply {
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, resources.getDimension(R.dimen.tv_browse_title_size))
            layoutParams.height = resources.getDimensionPixelSize(R.dimen.tv_browse_title_height)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        actionsAdapter = ArrayObjectAdapter(ActionPresenter())

        operationsAdapter = ArrayObjectAdapter(ActionPresenter())
        toolsAdapter = ArrayObjectAdapter(ClassPresenterSelector()
            .addClassPresenter(TvAction::class.java,ActionPresenter())
            .addClassPresenter(TvFunctionCard::class.java,FunctionCardPresenter()))
        connectionAdapter = ArrayObjectAdapter(ClassPresenterSelector()
            .addClassPresenter(TvAction::class.java,ActionPresenter())
            .addClassPresenter(TvConnectionCard::class.java,ConnectionCardPresenter())
            .addClassPresenter(TvLanProxyCard::class.java,LanProxyCardPresenter())
            .addClassPresenter(TvQualityCard::class.java,QualityCardPresenter()))
        rowAdapter=ArrayObjectAdapter(StableTvRowPresenter(resources.configuration.screenWidthDp<600))
        adapter=rowAdapter
        onItemViewSelectedListener = OnItemViewSelectedListener { _, item, _, row ->
            if (item != null && row is ListRow) { focusedRow = row.headerItem.id; focusedId = itemId(item) }
        }
        onItemViewClickedListener = OnItemViewClickedListener { _, item, _, _ ->
            when (item) {
                is TvQualityCard -> showConnectionDiagnostics()
                is TvConnectionCard -> showConnectionDiagnostics()
                is TvLanProxyCard -> showLanProxyDetails(item)
                is TvProfileCard -> {resetFailoverChain();selectProfile(item.id)}
                is TvGroupCard -> showGroupActions(item.id)
                is TvFunctionCard -> openFullScreen(item.id)
                is TvEmptyHint -> {if(item.groupId>0)selectGroup(item.groupId);showImportMethods()}
                is TvAction -> if (item.available) handleAction(item.id) else toast(if (item.id == TOGGLE && DataStore.selectedProxy == 0L || item.id == PROFILE_ACTIONS) R.string.tv_choose_profile else if (item.id == UPDATE && groups.firstOrNull { it.id == DataStore.selectedGroup }?.type != GroupType.SUBSCRIPTION) R.string.tv_not_subscription else R.string.tv_wait)
            }
        }
        parentFragmentManager.setFragmentResultListener("diagnostic_repeat",viewLifecycleOwner) {_,_->
            if(phase==TvVpnPhase.CONNECTED)testActiveConnection()
        }
        parentFragmentManager.setFragmentResultListener("diagnostic_extended",viewLifecycleOwner) {_,_->runExtendedDiagnostics()}
        parentFragmentManager.setFragmentResultListener("diagnostic_probe_targets",viewLifecycleOwner) {_,_->
            val targetId = if (phase == TvVpnPhase.CONNECTED) activeProfileId() else DataStore.selectedProxy
            if (targetId > 0L) runTargetReachabilityProbe(targetId)
        }
        restoreAfterLoad = true
        view.post {
            rowsSupportFragment?.verticalGridView?.apply {
                setAnimateChildLayout(false)
                if (resources.configuration.screenWidthDp < 600) setFocusScrollStrategy(BaseGridView.FOCUS_SCROLL_ITEM)
            }
        }
        refreshCards(); requestSnapshot()
    }
    override fun onStart() {
        super.onStart()
        connection.updateConnectionId(SagerConnection.CONNECTION_ID_MAIN_ACTIVITY_FOREGROUND)
        ProfileManager.addListener(profileListener); GroupManager.addListener(groupListener)
        io.nekohasekai.sagernet.ui.update.AutoAppUpdateManager.addListener(autoUpdateListener)
        ProfileQualityBackgroundManager.addListener(qualityMonitorListener)
        val updateFilter = android.content.IntentFilter().apply {
            addAction(io.nekohasekai.sagernet.ui.update.AutoAppUpdateManager.ACTION_STATE_CHANGED)
            addAction(ProfileQualityBackgroundManager.ACTION_PROGRESS)
        }
        val servicePerm = "${requireContext().packageName}.SERVICE"
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
            requireContext().registerReceiver(
                autoUpdateReceiver,
                updateFilter,
                servicePerm,
                null,
                android.content.Context.RECEIVER_NOT_EXPORTED,
            )
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            requireContext().registerReceiver(
                autoUpdateReceiver,
                updateFilter,
                servicePerm,
                null,
            )
        }
    }
    override fun onResume() {
        super.onResume()
        requestSnapshot()
        maybeAutoCheck()
        io.nekohasekai.sagernet.ui.update.AutoAppUpdateManager.maybeCheckOnResume(requireContext())
        ProfileQualityBackgroundManager.ensureScheduled(requireContext())
        if (pendingAutoUpdateInstall && isAdded && view != null) {
            val updater = io.nekohasekai.sagernet.ui.update.GitHubUpdater(requireContext().applicationContext)
            if (updater.canInstall()) {
                pendingAutoUpdateInstall = false
                installAutoUpdateReady()
            }
        }
    }
    override fun onPause() { restoreAfterLoad = true; super.onPause() }
    override fun onStop() {
        ProfileManager.removeListener(profileListener); GroupManager.removeListener(groupListener)
        io.nekohasekai.sagernet.ui.update.AutoAppUpdateManager.removeListener(autoUpdateListener)
        ProfileQualityBackgroundManager.removeListener(qualityMonitorListener)
        runCatching { requireContext().unregisterReceiver(autoUpdateReceiver) }
        connection.updateConnectionId(SagerConnection.CONNECTION_ID_MAIN_ACTIVITY_BACKGROUND)
        subscriptionJob?.cancel(); testJob?.cancel(); healthJob?.cancel(); extendedJob?.cancel()
        dialog?.dismiss(); dialog = null
        super.onStop()
    }
    override fun onDestroyView() {
        loadJob?.cancel(); subscriptionJob?.cancel(); dialog?.dismiss(); dialog = null
        super.onDestroyView()
    }
    override fun onDestroy() { activity?.let { connection.disconnect(it) }; super.onDestroy() }
    override fun onSaveInstanceState(outState: Bundle) {
        outState.putLong("tv_focus_row", focusedRow); outState.putLong("tv_focus_item", focusedId)
        super.onSaveInstanceState(outState)
    }

    private data class Snapshot(val groups: List<ProxyGroup>, val cards: Map<Long,List<TvProfileCard>>, val selectedName: String, val activeName: String)
    private fun requestSnapshot() {
        // Managers can call listeners on a worker thread. Post before accessing view lifecycle.
        view?.post {
            if (view == null) return@post
            loadJob?.cancel()
            loadJob = viewLifecycleOwner.lifecycleScope.launch {
                delay(60) // Coalesce subscription/import batches into one DB read.
                try {
                    val snapshot = withContext(Dispatchers.IO) {
                        DataStore.currentGroup() // Ensure a valid initial basic group exists.
                        val available = SagerDatabase.groupDao.allGroups()
                        if (available.none { it.id == DataStore.selectedGroup } && available.isNotEmpty()) DataStore.selectedGroup = available.first().id
                        val entities=SagerDatabase.proxyDao.getAll().groupBy {it.groupId}
                        val qualityHistory=ProfileQualityStore.readAll()
                        val snapshotNow=System.currentTimeMillis()
                        val cards=available.associate {group ->
                            val entries=entities[group.id].orEmpty()
                            val ordered=when(group.order) {
                                GroupOrder.BY_NAME -> entries.sortedBy {it.displayName()}
                                GroupOrder.BY_DELAY -> entries.sortedBy {
                                    when {
                                        it.status == 1 && it.ping > 0 -> it.ping
                                        else -> qualityHistory[it.id]?.takeIf { s -> s.consecutiveFailures == 0 && s.ewmaRttMs > 0 }?.ewmaRttMs ?: 114514
                                    }
                                }
                                GroupOrder.BY_QUALITY -> ProfileQualityStore.sortEntities(entries, nowMs = snapshotNow)
                                else -> entries.sortedBy {it.userOrder}
                            }
                            group.id to ordered.map { entity ->
                                val byeBadge = io.nekohasekai.sagernet.byedpi.ByeDpiProfileStore.formatStatusLabel(entity.id, entity)
                                val speedBadge = if (byeBadge == null) {
                                    qualityHistory[entity.id]?.ewmaRxBps?.let { io.nekohasekai.sagernet.byedpi.ByeDpiProfileStore.formatMbpsShort(it) }
                                } else {
                                    null
                                }
                                val subtitle = buildString {
                                    append(entity.displayType())
                                    if (byeBadge != null) append(" · ").append(byeBadge)
                                    else if (speedBadge != null) append(" · ").append(speedBadge)
                                    qualityByProfile[entity.id]?.let {
                                        append(getString(R.string.tv_quality_profile, it.successes, TvGroupQuality.SAMPLES))
                                    }
                                    when (entity.status) {
                                        1 -> append(" · ").append(entity.ping).append(" ms")
                                        2, 3 -> append(" · ").append(getString(R.string.tv_test_unavailable))
                                    }
                                }
                                TvProfileCard(entity.id, entity.displayName().orEmpty(), subtitle, entity.requireBean().serverAddress.orEmpty(), false, null, group.id)
                            }
                        }
                        Snapshot(available,cards,ProfileManager.getProfile(DataStore.selectedProxy)?.displayName().orEmpty(),
                            ProfileManager.getProfile(activeProfileId())?.displayName().orEmpty())
                    }
                    groups=snapshot.groups;groupProfiles=snapshot.cards;profiles=groupProfiles[DataStore.selectedGroup].orEmpty()
                    selectedName=snapshot.selectedName;activeName=snapshot.activeName
                    val lostProfile = focusedRow>=TvGroupRows.BASE &&
                        (groups.none {TvGroupRows.row(it.id)==focusedRow} ||
                         (focusedId>0 && groupProfiles[focusedRow-TvGroupRows.BASE].orEmpty().none {it.id==focusedId}))
                    refreshCards();maybeAutoCheck()
                    if (restoreAfterLoad || lostProfile) { restoreAfterLoad = false; restoreFocus() }
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { toast(R.string.tv_operation_failed) }
            }
        }
    }
    private fun activeProfileId(): Long = if (phase == TvVpnPhase.CONNECTING) DataStore.selectedProxy else DataStore.currentProfile

    private fun phaseLabel(): String = getString(if (!serviceReady) R.string.tv_unavailable else when (phase) {
        TvVpnPhase.CONNECTING -> R.string.tv_connecting
        TvVpnPhase.CONNECTED -> R.string.tv_connected
        TvVpnPhase.STOPPING -> R.string.tv_stopping
        else -> R.string.tv_idle
    })
    private fun refreshCards() {
        if (view == null || !::actionsAdapter.isInitialized) return
        title = "TunXBox · ${phaseLabel()}"
        val command = TvInteractionPolicy.primary(phase, DataStore.selectedProxy, activeProfileId(), serviceReady)
        val label = when (command) {
            TvVpnCommand.START -> R.string.tv_start
            TvVpnCommand.RELOAD -> R.string.tv_switch_profile
            TvVpnCommand.STOP -> if (phase == TvVpnPhase.CONNECTING) R.string.tv_cancel else R.string.tv_stop
            else -> if (phase == TvVpnPhase.STOPPING) R.string.tv_stopping else R.string.tv_start
        }
        val names = mutableListOf(phaseLabel())
        if (selectedName.isNotBlank()) names.add(getString(R.string.tv_selected_name, selectedName))
        else names.add(getString(R.string.tv_no_selection))
        if (phase in setOf(TvVpnPhase.CONNECTING, TvVpnPhase.CONNECTED, TvVpnPhase.STOPPING) && activeName.isNotBlank() && activeName != selectedName) names.add(getString(R.string.tv_active_name, activeName))
        val group = groups.firstOrNull { it.id == DataStore.selectedGroup }
        val toggleTint = when {
            phase == TvVpnPhase.CONNECTED -> android.graphics.Color.rgb(74, 222, 128)
            phase == TvVpnPhase.CONNECTING || phase == TvVpnPhase.STOPPING -> android.graphics.Color.rgb(251, 191, 36)
            else -> null
        }
        val updateSnapshot = io.nekohasekai.sagernet.ui.update.AutoAppUpdateManager.readSnapshot(requireContext())
        val (updateTitle, updateSubtitle, updateHighlighted, updateTint) = buildUpdateTilePresentation(updateSnapshot)
        actionsAdapter.setItems(listOf(
            TvAction(TOGGLE, getString(label), names.joinToString("\n"), if (command == TvVpnCommand.STOP) R.drawable.ic_service_active else R.drawable.ic_service_idle, command != TvVpnCommand.NONE, highlighted = phase == TvVpnPhase.CONNECTED, iconTint = toggleTint),
            TvAction(GROUPS, getString(R.string.tv_groups), group?.let { getString(R.string.tv_group_count, it.displayName(), profiles.size) } ?: "", R.drawable.ic_remote_groups),
            TvAction(ADD_PROFILE, getString(R.string.add_profile), getString(R.string.tv_add_profile_hint), R.drawable.ic_action_note_add),
            TvAction(PHONE_MODE, getString(R.string.tv_phone_mode), getString(R.string.tv_phone_mode_hint), R.drawable.ic_remote_phone),
            TvAction(APP_UPDATE, updateTitle, updateSubtitle, R.drawable.ic_baseline_update_24, highlighted = updateHighlighted, iconTint = updateTint)
        ), diff)
        val updating = group != null && GroupUpdater.updating.contains(group.id)
        toolsAdapter.setItems(listOf(TvAction(FULL_TOOLS,getString(R.string.tv_all_functions),getString(R.string.tv_all_functions_hint),R.drawable.baseline_construction_24))+
            TvFunctionCatalog.entries(requireContext(),DataStore.enableClashAPI,io.nekohasekai.sagernet.ktx.isPlay).map {TvFunctionCard(it.id,it.title)}, diff)
        val ruProtectionOn = DataStore.ruProtection
        val ruExcludedCount = if (ruProtectionOn) io.nekohasekai.sagernet.bg.RuProtectionManager.activeExcludedCount() else 0
        val exitVpsOn = DataStore.globalExitProxyEnabled && DataStore.globalExitProxy > 0L
        val exitVpsSummary = io.nekohasekai.sagernet.ui.RuExitAndMonitorUiHelper.formatExitVpsSummary(requireContext())
        operationsAdapter.setItems(listOf(
            TvAction(PROFILE_ACTIONS, getString(R.string.tv_actions), getString(R.string.tv_actions_hint), R.drawable.ic_image_edit, DataStore.selectedProxy > 0),
            TvAction(UPDATE, getString(R.string.tv_update_group), getString(if (updating) R.string.tv_updating else if (group?.type != GroupType.SUBSCRIPTION) R.string.tv_not_subscription else R.string.tv_update_group), R.drawable.ic_social_share, group?.type == GroupType.SUBSCRIPTION && !updating),
            TvAction(SUBSCRIPTION_DIAGNOSTICS, getString(R.string.subscription_attempt_title), getString(R.string.subscription_attempt_description), R.drawable.ic_baseline_bug_report_24, group?.type == GroupType.SUBSCRIPTION),
            TvAction(HOME, getString(R.string.tv_home), getString(R.string.tv_home_hint), R.drawable.ic_maps_directions),
            TvAction(BYEDPI_STANDALONE, getString(R.string.byedpi_standalone_tile_title), getString(R.string.byedpi_standalone_tile_hint), R.drawable.ic_baseline_security_24),
            TvAction(RU_PROTECTION, getString(R.string.ru_protection_tv_tile_title), if (ruProtectionOn) getString(R.string.ru_protection_tv_status_on, ruExcludedCount) else getString(R.string.ru_protection_tv_status_off), R.drawable.ic_baseline_security_24, highlighted = ruProtectionOn, iconTint = if (ruProtectionOn) android.graphics.Color.rgb(74, 222, 128) else null),
            TvAction(EXIT_VPS, getString(R.string.global_exit_vps_title), exitVpsSummary, R.drawable.ic_baseline_nat_24, highlighted = exitVpsOn, iconTint = if (exitVpsOn) android.graphics.Color.rgb(96, 165, 250) else null),
            TvAction(APP_MONITOR, getString(R.string.app_monitor_title), getString(R.string.app_monitor_tile_hint), R.drawable.ic_navigation_apps),
            TvAction(CLI_CONSOLE, getString(R.string.tv_cli_tile_title), getString(R.string.tv_cli_tile_hint), R.drawable.ic_baseline_bug_report_24),
            TvAction(MORE, getString(R.string.tv_more_import), getString(R.string.tv_more_hint), R.drawable.ic_action_note_add),
            TvAction(RESTART_APP, getString(R.string.app_restart), getString(R.string.app_restart_hint), R.drawable.ic_baseline_refresh_24),
            TvAction(CLOSE_APP, getString(R.string.app_close), getString(R.string.app_close_hint), R.drawable.ic_navigation_close)
        ), diff)
        val rows=mutableListOf(ListRow(HeaderItem(ROW_ACTIONS,getString(R.string.tv_row_actions)),actionsAdapter),
            ListRow(HeaderItem(ROW_CONNECTION,getString(R.string.tv_connection_row)),connectionAdapter))
        groupAdapters.keys.retainAll(groups.map {it.id}.toSet())
        for(g in TvGroupRows.orderedGroupIds(groups.map {it.id},DataStore.selectedGroup).map {id->groups.first {it.id==id}}) {
            val groupAdapter=groupAdapters.getOrPut(g.id){ArrayObjectAdapter(ClassPresenterSelector()
                .addClassPresenter(TvGroupCard::class.java,GroupCardPresenter())
                .addClassPresenter(TvProfileCard::class.java,ProfileCardPresenter {openProfileActions(it)})
                .addClassPresenter(TvEmptyHint::class.java,ProfileCardPresenter {openProfileActions(it)}))}
            val collapsed=TvGroupViewPreferences.isCollapsed(g.id)
            val activeProg = explicitQualityProgress?.takeIf { it.groupId == g.id }
                ?: ProfileQualityBackgroundManager.currentProgress?.takeIf { it.groupId == g.id }
            val progText = activeProg?.let {
                if (it.stage == "BYEDPI_TUNE") {
                    getString(R.string.byedpi_bg_progress, it.completed, it.total)
                } else {
                    getString(R.string.tv_quality_bg_progress, it.completed, it.total)
                }
            }
            val cards=mutableListOf<Any>(TvGroupCard(g.id,g.displayName(),groupProfiles[g.id].orEmpty().size,g.id==DataStore.selectedGroup,collapsed,progText))
            if (!collapsed) {
                if(groupProfiles[g.id].isNullOrEmpty())cards.add(TvEmptyHint(getString(R.string.tv_empty),g.id))
                else cards.addAll(groupProfiles[g.id].orEmpty().map {it.copy(selected=it.id==DataStore.selectedProxy,
                    activePhase=if(it.id==activeProfileId()&&phase in setOf(TvVpnPhase.CONNECTING,TvVpnPhase.CONNECTED,TvVpnPhase.STOPPING))phase else null)})
            }
            groupAdapter.setItems(cards,diff)
            rows.add(ListRow(HeaderItem(TvGroupRows.row(g.id),
                if (collapsed) getString(R.string.tv_group_header_collapsed,g.displayName()) else g.displayName()),groupAdapter))
        }
        rows.add(ListRow(HeaderItem(ROW_OPERATIONS,getString(R.string.tv_operations_row)),operationsAdapter))
        rows.add(ListRow(HeaderItem(ROW_TOOLS,getString(R.string.tv_all_functions)),toolsAdapter))
        rowAdapter.setItems(rows,object: DiffCallback<ListRow>() {
            override fun areItemsTheSame(old: ListRow,new: ListRow)=old.headerItem.id==new.headerItem.id
            override fun areContentsTheSame(old: ListRow,new: ListRow)=old.headerItem.name==new.headerItem.name&&old.adapter===new.adapter
        })
        refreshConnectionCards()
    }
    private fun refreshConnectionCards() {
        if (view == null || !::connectionAdapter.isInitialized) return
        val result=healthResult
        val failed=if(phase in setOf(TvVpnPhase.IDLE,TvVpnPhase.STOPPED))io.nekohasekai.sagernet.ui.diagnostics.ConnectionDiagnosticJournal.read(DataStore.selectedProxy)?.takeIf {it.category!=null} else null
        val short=when {
            phase!=TvVpnPhase.CONNECTED&&failed!=null -> getString(R.string.diagnostic_failed_short,TvHealthReason.short(requireContext(),failed.category!!))
            phase!=TvVpnPhase.CONNECTED -> phaseLabel()
            healthJob?.isActive==true -> checkingLabel()
            result==null -> health.takeIf {it==getString(R.string.diagnostic_check_cancelled)}?:getString(R.string.diagnostic_unchecked_short)
            result.available -> getString(R.string.diagnostic_ok_short,result.elapsedMs)
            else -> getString(R.string.diagnostic_failed_short,TvHealthReason.short(requireContext(),result.category!!))
        }
        val healthy = when {
            phase != TvVpnPhase.CONNECTED && failed != null -> false
            phase != TvVpnPhase.CONNECTED -> null
            healthJob?.isActive == true -> null
            result != null -> result.available
            else -> null
        }
        val statusCards=mutableListOf<Any>(TvConnectionCard(STATUS,
            activeName.ifBlank {selectedName.ifBlank {getString(R.string.tv_no_selection)}},
            getString(R.string.diagnostic_sent,if(statsAt==0L)getString(R.string.diagnostic_stats_waiting) else bytes(stats.txTotal)),
            getString(R.string.diagnostic_received,if(statsAt==0L)getString(R.string.diagnostic_stats_waiting) else bytes(stats.rxTotal)),short,healthy),
            TvQualityCard(DIAGNOSTICS,getString(R.string.diagnostic_title),short,
                result?.let {getString(R.string.tv_quality_age,((System.currentTimeMillis()-it.attemptedAt).coerceAtLeast(0)/1000))}
                    ?:getString(R.string.diagnostic_unchecked_short),
                if(statsAt==0L)getString(R.string.diagnostic_stats_waiting) else getString(R.string.tv_quality_rates,bytes(stats.txRateProxy),bytes(stats.rxRateProxy)),healthy))
        // Second tile: every address clients may enter, and only while the proxy can work.
        if (phase == TvVpnPhase.CONNECTED && DataStore.allowAccess) {
            currentLanEntries().takeIf { it.isNotEmpty() }?.let { entries ->
                statusCards.add(1, TvLanProxyCard(LAN_PROXY, entries, DataStore.mixedPort))
            }
        }
        if (phase == TvVpnPhase.CONNECTED) statusCards.add(TvAction(YOUTUBE, getString(R.string.tv_youtube), getString(R.string.tv_youtube_hint), R.drawable.ic_baseline_tv_24))
        val failoverOrder = TvAutoFailoverPreferences.fallbackOrder
        val failoverEnabled = TvAutoFailoverPreferences.enabled
        statusCards.add(TvAction(AUTO_FAILOVER,
            getString(if (failoverEnabled) R.string.tv_auto_failover_on else R.string.tv_auto_failover_off),
            if (failoverOrder.isEmpty()) getString(R.string.tv_auto_failover_hint_empty)
            else getString(R.string.tv_auto_failover_hint_count, failoverOrder.size),
            R.drawable.ic_remote_groups,
            highlighted = failoverEnabled,
            iconTint = if (failoverEnabled) android.graphics.Color.rgb(56, 189, 248) else null))
        statusCards.add(TvAction(YOUTUBE_RESTART, getString(R.string.tv_youtube_restart), getString(R.string.tv_youtube_restart_hint), R.drawable.ic_baseline_refresh_24))
        val overlayEnabled = TvOverlayPreferences.isEnabled()
        statusCards.add(
            TvAction(
                TV_OVERLAY,
                getString(R.string.tv_overlay_tile_title),
                TvOverlayUiHelper.formatTileSubtitle(requireContext()),
                R.drawable.ic_baseline_tv_24,
                highlighted = overlayEnabled,
                iconTint = if (overlayEnabled) android.graphics.Color.rgb(56, 189, 248) else null,
            ),
        )
        connectionAdapter.setItems(statusCards, diff)
    }
    private fun failoverScopeEntities(all: List<ProxyEntity>): List<ProxyEntity> {
        val currentGroup = DataStore.selectedGroup
        val inGroup = all.filter { it.groupId == currentGroup }
        return if (inGroup.any { ProfileCatalogPolicy.isEligibleFailoverProfile(it) }) inGroup else all
    }

    private fun applyAutoFailoverIds(
        ids: List<Long>,
        all: List<ProxyEntity>,
        connectIfNeeded: Boolean,
        enableSmart: Boolean = true,
    ) {
        val cleanIds = ids.distinct().filter { id ->
            val e = all.firstOrNull { it.id == id }
            e != null && ProfileCatalogPolicy.isEligibleFailoverProfile(e)
        }
        if (cleanIds.isEmpty()) {
            toast(R.string.tv_auto_failover_no_profiles)
            return
        }
        if (enableSmart) TvAutoFailoverPreferences.smartRankingEnabled = true
        TvAutoFailoverPreferences.fallbackOrder = cleanIds
        TvAutoFailoverPreferences.enabled = true
        if (TvAutoFailoverPreferences.smartRankingEnabled) {
            TvAutoFailoverCoordinator.reRankCheckedProfiles()
        }
        resetFailoverChain()

        val orderedIds = TvAutoFailoverPreferences.fallbackOrder.ifEmpty { cleanIds }
        val topId = orderedIds.first()
        val topEntity = all.firstOrNull { it.id == topId }
        val activeId = activeProfileId()
        val needSwitchOrConnect = connectIfNeeded &&
            (phase == TvVpnPhase.IDLE || phase == TvVpnPhase.STOPPED || activeId !in orderedIds)

        if (needSwitchOrConnect && topEntity != null && TvInteractionPolicy.canSelect(phase)) {
            DataStore.selectedProxy = topEntity.id
            DataStore.selectedGroup = topEntity.groupId
            selectedName = topEntity.displayName().orEmpty()
            refreshCards()
            launchWork {
                withContext(Dispatchers.IO) { ProfileManager.postUpdate(topEntity.id, true) }
            }
            when (phase) {
                TvVpnPhase.CONNECTED -> {
                    SagerNet.reloadService()
                    toast(getString(R.string.tv_auto_failover_applied_connect, orderedIds.size, selectedName))
                }
                TvVpnPhase.IDLE, TvVpnPhase.STOPPED -> {
                    connect.launch(null)
                    toast(getString(R.string.tv_auto_failover_applied_connect, orderedIds.size, selectedName))
                }
                else -> toast(getString(R.string.tv_auto_failover_applied_count, orderedIds.size))
            }
        } else {
            refreshCards()
            toast(getString(R.string.tv_auto_failover_applied_count, orderedIds.size))
        }
    }

    private fun runAiCapabilityFlow(
        all: List<ProxyEntity>,
        forceRefresh: Boolean,
        autoApplyOnSuccess: Boolean,
    ) {
        val ctx = requireContext().applicationContext
        val scoped = failoverScopeEntities(all)
        val aiTitleView = getString(R.string.tv_auto_failover_ai_probing_title)
        var progressDialog: AlertDialog? = null
        var cancelled = false
        val job = launchWorkJob {
            val reports = try {
                AiCapabilityProbe.probeCandidates(
                    context = ctx,
                    entities = scoped,
                    forceRefresh = forceRefresh,
                ) { p ->
                    view?.post {
                        if (!isAdded || progressDialog == null) return@post
                        val msg = getString(
                            R.string.tv_auto_failover_ai_probing_body,
                            p.completed,
                            p.total,
                            p.currentName.ifBlank { "…" },
                            p.verifiedAiCount,
                        )
                        progressDialog?.setMessage(msg)
                    }
                }
            } finally {
                view?.post { progressDialog?.dismiss() }
            }
            if (cancelled || !isAdded) return@launchWorkJob

            val stats = withContext(Dispatchers.IO) { ProfileQualityStore.readAll() }
            val aiIds = AutoFailoverPresetPolicy.pickAiVerifiedIds(
                candidates = scoped.map { it.toFailoverCandidateInfo() },
                aiReports = reports,
                statsById = stats,
            )
            if (aiIds.isEmpty()) {
                toast(R.string.tv_auto_failover_ai_none)
                return@launchWorkJob
            }
            if (autoApplyOnSuccess) {
                applyAutoFailoverIds(aiIds, all, connectIfNeeded = true)
            } else {
                val byId = scoped.associateBy { it.id }
                val lines = aiIds.mapNotNull { id ->
                    val entity = byId[id] ?: return@mapNotNull null
                    val badge = reports[id]?.shortBadge().orEmpty()
                    val rtt = entity.ping.takeIf { it > 0 }?.let { " · ${it}ms" } ?: ""
                    "• ${entity.displayName()} ($badge$rtt)"
                }.joinToString("\n")
                show(
                    AlertDialog.Builder(requireContext())
                        .setTitle(getString(R.string.tv_auto_failover_ai_result_title, aiIds.size))
                        .setMessage(lines)
                        .setPositiveButton(R.string.tv_auto_failover_ai_use_btn) { _, _ ->
                            applyAutoFailoverIds(aiIds, all, connectIfNeeded = true)
                        }
                        .setNegativeButton(android.R.string.cancel, null),
                )
            }
        }
        progressDialog = show(
            AlertDialog.Builder(requireContext())
                .setTitle(aiTitleView)
                .setMessage(getString(R.string.tv_auto_failover_ai_probing_body, 0, scoped.size, "…", 0))
                .setNegativeButton(android.R.string.cancel) { _, _ ->
                    cancelled = true
                    job?.cancel()
                },
        )
    }

    private fun runVideoStreamingFlow(
        all: List<ProxyEntity>,
        forceRefresh: Boolean,
        autoApplyOnSuccess: Boolean,
    ) {
        val ctx = requireContext().applicationContext
        val scoped = failoverScopeEntities(all)
        val ytTitle = getString(R.string.tv_auto_failover_yt_probing_title)
        var progressDialog: AlertDialog? = null
        var cancelled = false
        val job = launchWorkJob {
            val reports = try {
                VideoStreamingProbe.probeCandidates(
                    context = ctx,
                    entities = scoped,
                    forceRefresh = forceRefresh,
                ) { p ->
                    view?.post {
                        if (!isAdded || progressDialog == null) return@post
                        val msg = getString(
                            R.string.tv_auto_failover_yt_probing_body,
                            p.completed,
                            p.total,
                            p.currentName.ifBlank { "…" },
                            p.verified4kCount,
                        )
                        progressDialog?.setMessage(msg)
                    }
                }
            } finally {
                view?.post { progressDialog?.dismiss() }
            }
            if (cancelled || !isAdded) return@launchWorkJob

            val stats = withContext(Dispatchers.IO) { ProfileQualityStore.readAll() }
            val ytIds = AutoFailoverPresetPolicy.pickYouTube4kIds(
                candidates = scoped.map { it.toFailoverCandidateInfo() },
                videoReports = reports,
                statsById = stats,
            )
            if (ytIds.isEmpty()) {
                toast(R.string.tv_auto_failover_yt_none)
                return@launchWorkJob
            }
            if (autoApplyOnSuccess) {
                applyAutoFailoverIds(ytIds, all, connectIfNeeded = true)
            }
        }
        progressDialog = show(
            AlertDialog.Builder(requireContext())
                .setTitle(ytTitle)
                .setMessage(getString(R.string.tv_auto_failover_yt_probing_body, 0, scoped.size, "…", 0))
                .setNegativeButton(android.R.string.cancel) { _, _ ->
                    cancelled = true
                    job?.cancel()
                },
        )
    }

    private fun runTargetReachabilityProbe(profileId: Long) {
        val ctx = requireContext().applicationContext
        var progressDialog: AlertDialog? = null
        var cancelled = false
        val job = launchWorkJob {
            val entity = withContext(Dispatchers.IO) { ProfileManager.getProfile(profileId) }
                ?: return@launchWorkJob
            view?.post {
                progressDialog?.setMessage(
                    getString(R.string.diagnostic_probe_targets_running, entity.displayName().orEmpty()),
                )
            }
            val summary = try {
                VideoStreamingProbe.probeAllTargetsForSingleProfile(ctx, entity)
            } finally {
                view?.post { progressDialog?.dismiss() }
            }
            if (cancelled || !isAdded) return@launchWorkJob
            val ai = summary.aiReport
            val vid = summary.videoReport
            val mbpsText = if (vid.cdnBytesPerSecond > 0L) {
                String.format("%.1f Мбит/с (%s)", vid.cdnBytesPerSecond * 8.0 / 1_000_000.0, vid.tierLabel())
            } else {
                if (vid.youtubeReachable) "${vid.cdnLatencyMs}ms" else "недоступен"
            }
            val body = buildString {
                append("${entity.displayName()}\n\n")
                append("• Страна выхода (Trace): ${ai.countryCode.ifBlank { "не определена" }}\n")
                append("• YouTube / CDN: $mbpsText\n")
                append("• Gemini: ${if (ai.geminiOk) "OK ✓" else "Нет / Блок"}\n")
                append("• ChatGPT (OpenAI): ${if (ai.openaiOk) "OK ✓" else "Нет / Блок"}\n")
                append("• Claude (Anthropic): ${if (ai.claudeOk) "OK ✓" else "Нет / Блок"}")
                if (summary.timedOutOrError) {
                    append("\n\n").append(getString(R.string.diagnostic_probe_targets_hint_byedpi))
                }
            }
            show(
                AlertDialog.Builder(requireContext())
                    .setTitle(R.string.diagnostic_probe_targets_title)
                    .setMessage(body)
                    .setPositiveButton(android.R.string.ok, null),
            )
            requestSnapshot()
        }
        progressDialog = show(
            AlertDialog.Builder(requireContext())
                .setTitle(R.string.diagnostic_probe_targets_title)
                .setMessage(getString(R.string.diagnostic_probe_targets_running, "…"))
                .setNegativeButton(android.R.string.cancel) { _, _ ->
                    cancelled = true
                    job?.cancel()
                },
        )
    }

    private fun showAutoFailover() {
        launchWork {
            val all = withContext(Dispatchers.IO) { SagerDatabase.proxyDao.getAll() }
            if (all.isEmpty()) {
                toast(R.string.tv_auto_failover_no_profiles)
                return@launchWork
            }
            val ctx = requireContext()
            val scoped = failoverScopeEntities(all)
            val eligibleCount = AutoFailoverPresetPolicy.partitionEligible(scoped.map { it.toFailoverCandidateInfo() }).first.size
            if (eligibleCount == 0 && !TvAutoFailoverPreferences.enabled) {
                toast(R.string.tv_auto_failover_no_profiles)
                return@launchWork
            }

            val stats = withContext(Dispatchers.IO) { ProfileQualityStore.readAll() }
            val aiReports = withContext(Dispatchers.IO) { AiCapabilityStore.readAll(ctx) }
            val videoReports = withContext(Dispatchers.IO) { VideoStreamingStore.readAll(ctx) }
            val nowMs = System.currentTimeMillis()
            val freshAiIds = AutoFailoverPresetPolicy.pickAiVerifiedIds(
                candidates = scoped.map { it.toFailoverCandidateInfo() },
                aiReports = aiReports.filterValues { it.isFresh(nowMs) },
                statsById = stats,
                nowMs = nowMs,
            )
            val freshYtIds = AutoFailoverPresetPolicy.pickYouTube4kIds(
                candidates = scoped.map { it.toFailoverCandidateInfo() },
                videoReports = videoReports.filterValues { it.isFresh(nowMs) },
                statsById = stats,
                nowMs = nowMs,
            )

            val enabled = TvAutoFailoverPreferences.enabled
            val smartOn = TvAutoFailoverPreferences.smartRankingEnabled
            val menuTitle = if (enabled) {
                getString(R.string.tv_auto_failover_menu_status_on, TvAutoFailoverPreferences.fallbackOrder.size)
            } else {
                getString(R.string.tv_auto_failover_menu_status_off)
            }

            val aiItem = if (freshAiIds.isNotEmpty()) {
                getString(R.string.tv_auto_failover_preset_ai_cached, freshAiIds.size)
            } else {
                getString(R.string.tv_auto_failover_preset_ai)
            }
            val ytItem = if (freshYtIds.isNotEmpty()) {
                getString(R.string.tv_auto_failover_preset_yt_cached, freshYtIds.size)
            } else {
                getString(R.string.tv_auto_failover_preset_yt)
            }

            val options = mutableListOf<Pair<String, () -> Unit>>(
                getString(R.string.tv_auto_failover_preset_best) to {
                    val bestIds = AutoFailoverPresetPolicy.pickBestFastIds(
                        candidates = scoped.map { it.toFailoverCandidateInfo() },
                        statsById = stats,
                        nowMs = nowMs,
                    )
                    applyAutoFailoverIds(bestIds, all, connectIfNeeded = true)
                },
                ytItem to {
                    if (freshYtIds.isNotEmpty()) {
                        applyAutoFailoverIds(freshYtIds, all, connectIfNeeded = true)
                    } else {
                        runVideoStreamingFlow(all, forceRefresh = false, autoApplyOnSuccess = true)
                    }
                },
                aiItem to {
                    if (freshAiIds.isNotEmpty()) {
                        applyAutoFailoverIds(freshAiIds, all, connectIfNeeded = true)
                    } else {
                        runAiCapabilityFlow(all, forceRefresh = false, autoApplyOnSuccess = true)
                    }
                },
                getString(R.string.tv_auto_failover_probe_ai_now) to {
                    runAiCapabilityFlow(all, forceRefresh = true, autoApplyOnSuccess = false)
                },
                getString(R.string.tv_auto_failover_preset_working) to {
                    val workingIds = AutoFailoverPresetPolicy.pickAllWorkingIds(
                        candidates = scoped.map { it.toFailoverCandidateInfo() },
                        statsById = stats,
                        nowMs = nowMs,
                    )
                    applyAutoFailoverIds(workingIds, all, connectIfNeeded = phase != TvVpnPhase.CONNECTED)
                },
                getString(R.string.tv_auto_failover_edit) to {
                    showAutoFailoverProfiles(all)
                },
                getString(if (smartOn) R.string.tv_auto_failover_smart_on else R.string.tv_auto_failover_smart_off) to {
                    launchWork {
                        val nextSmart = !smartOn
                        TvAutoFailoverPreferences.smartRankingEnabled = nextSmart
                        if (nextSmart) withContext(Dispatchers.IO) { TvAutoFailoverCoordinator.reRankCheckedProfiles() }
                        refreshCards()
                        showAutoFailover()
                    }
                },
                getString(R.string.tv_auto_failover_open_wizard) to {
                    io.nekohasekai.sagernet.ui.SetupWizardUi.openMainWizardDialog(requireActivity()) {
                        requestSnapshot()
                    }
                },
            )
            if (enabled) {
                options += getString(R.string.tv_auto_failover_rerank_now) to {
                    launchWork {
                        val ranked = withContext(Dispatchers.IO) { TvAutoFailoverCoordinator.reRankCheckedProfiles(forceSort = true) }
                        toast(getString(R.string.tv_auto_failover_reranked, ranked.size))
                        refreshCards()
                    }
                }
                options += getString(R.string.tv_auto_failover_disable) to {
                    TvAutoFailoverPreferences.reset()
                    resetFailoverChain()
                    toast(R.string.tv_auto_failover_disabled)
                    refreshCards()
                }
            }

            var menu: AlertDialog? = null
            menu = show(
                AlertDialog.Builder(ctx)
                    .setTitle(menuTitle)
                    .setItems(options.map { it.first }.toTypedArray()) { _, index ->
                        menu?.dismiss()
                        options.getOrNull(index)?.second?.invoke()
                    }
                    .setNegativeButton(android.R.string.cancel, null),
            )
            menu.listView?.requestFocus()
        }
    }

    /**
     * Multi-choice profile list with service-banner filtering, quality/AI badges, and live quick-pick
     * presets while keeping Save/Cancel buttons pinned inside a bounded TV height.
     */
    private fun showAutoFailoverProfiles(all: List<ProxyEntity>) {
        val context = requireContext()
        val scoped = failoverScopeEntities(all)
        val (eligibleInfo, hiddenCount) = AutoFailoverPresetPolicy.partitionEligible(
            scoped.map { it.toFailoverCandidateInfo() },
        )
        if (eligibleInfo.isEmpty()) {
            toast(R.string.tv_auto_failover_no_profiles)
            return
        }
        val byId = all.associateBy { it.id }
        val eligibleEntities = eligibleInfo.mapNotNull { byId[it.id] }
        val ordered = if (TvAutoFailoverPreferences.smartRankingEnabled) {
            ProfileQualityStore.sortEntities(eligibleEntities)
        } else {
            eligibleEntities
        }
        val stats = ProfileQualityStore.readAll()
        val aiReports = AiCapabilityStore.readAll(context)
        val videoReports = VideoStreamingStore.readAll(context)
        val nowMs = System.currentTimeMillis()
        val names = ordered.map { entity ->
            val q = stats[entity.id]
            val base = entity.displayName().orEmpty()
            val aiBadge = aiReports[entity.id]?.shortBadge()?.takeIf { it.isNotEmpty() }?.let { " · $it" } ?: ""
            val ytBadge = videoReports[entity.id]?.shortBadge()?.takeIf { it.isNotEmpty() }?.let { " · $it" } ?: ""
            val rxBadge = q?.ewmaRxBps?.takeIf { it > 0L }?.let {
                " · ${io.nekohasekai.sagernet.byedpi.ByeDpiProfileStore.formatMbpsShort(it)}"
            } ?: ""
            if (q != null && q.checksTotal > 0) {
                val sc = TvProfileQualityScorer.score(q, entity.ping, entity.status, nowMs)
                val tier = TvProfileQualityScorer.tier(q, entity.status)
                val statusHint = if (tier == 0) " · ${getString(R.string.tv_auto_failover_unreachable)}" else ""
                val pingPart = entity.ping.takeIf { it > 0 && tier > 0 }?.let { " · ${it}ms" } ?: ""
                "$base (★$sc$pingPart$rxBadge$ytBadge$aiBadge$statusHint)"
            } else {
                "$base$ytBadge$aiBadge"
            }
        }.toTypedArray()
        val checkedSet = TvAutoFailoverPreferences.fallbackOrder.toSet()
        val selected = ordered.map { it.id in checkedSet }
        val list = ListView(context).apply {
            choiceMode = ListView.CHOICE_MODE_MULTIPLE
            adapter = ArrayAdapter(context, android.R.layout.simple_list_item_multiple_choice, names)
            selected.forEachIndexed { index, checked -> if (checked) setItemChecked(index, true) }
        }
        val density = resources.displayMetrics.density
        val height = (TvLayoutPolicy.dialogListHeightDp(resources.configuration.screenHeightDp) * density).toInt()
        val frame = FrameLayout(context).apply { addView(list, FrameLayout.LayoutParams(-1, height)) }
        val title = if (hiddenCount > 0) {
            getString(R.string.tv_auto_failover_title_filtered, hiddenCount)
        } else {
            getString(R.string.tv_auto_failover_title)
        }
        val dialog = show(AlertDialog.Builder(context)
            .setTitle(title)
            .setView(frame)
            .setPositiveButton(R.string.tv_auto_failover_save) { _, _ ->
                val checked = list.checkedItemPositions
                val ids = ordered.filterIndexed { index, _ -> checked?.get(index, false) == true }.map { it.id }
                TvAutoFailoverPreferences.fallbackOrder = ids
                TvAutoFailoverPreferences.enabled = ids.isNotEmpty()
                if (TvAutoFailoverPreferences.smartRankingEnabled && ids.isNotEmpty()) {
                    TvAutoFailoverCoordinator.reRankCheckedProfiles()
                }
                resetFailoverChain()
                refreshCards()
            }
            .setNeutralButton(R.string.tv_auto_failover_quick_select, null)
            .setNegativeButton(android.R.string.cancel, null))
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL)?.setOnClickListener {
            val orderedInfo = ordered.map { it.toFailoverCandidateInfo() }
            val currentStats = ProfileQualityStore.readAll()
            val currentAi = AiCapabilityStore.readAll(context)
            val currentYt = VideoStreamingStore.readAll(context)
            var quickDlg: AlertDialog? = null
            quickDlg = show(
                AlertDialog.Builder(context)
                    .setTitle(R.string.tv_auto_failover_quick_select)
                    .setItems(
                        arrayOf(
                            getString(R.string.tv_auto_failover_quick_best, AutoFailoverPresetPolicy.DEFAULT_BEST_LIMIT),
                            getString(R.string.tv_auto_failover_preset_yt),
                            getString(R.string.tv_auto_failover_preset_working),
                            getString(R.string.tv_auto_failover_preset_ai),
                            getString(R.string.tv_auto_failover_quick_clear),
                        ),
                    ) { _, qIndex ->
                        quickDlg?.dismiss()
                        fun applySelection(targetIds: Set<Long>) {
                            ordered.forEachIndexed { idx, entity ->
                                list.setItemChecked(idx, entity.id in targetIds)
                            }
                        }
                        when (qIndex) {
                            0 -> applySelection(
                                AutoFailoverPresetPolicy.pickBestFastIds(orderedInfo, currentStats).toSet(),
                            )
                            1 -> {
                                val ytIds = AutoFailoverPresetPolicy.pickYouTube4kIds(
                                    candidates = orderedInfo,
                                    videoReports = currentYt,
                                    statsById = currentStats,
                                ).toSet()
                                if (ytIds.isNotEmpty()) {
                                    applySelection(ytIds)
                                } else {
                                    dialog.dismiss()
                                    runVideoStreamingFlow(all, forceRefresh = false, autoApplyOnSuccess = true)
                                }
                            }
                            2 -> applySelection(
                                AutoFailoverPresetPolicy.pickAllWorkingIds(orderedInfo, currentStats).toSet(),
                            )
                            3 -> {
                                val aiIds = AutoFailoverPresetPolicy.pickAiVerifiedIds(
                                    candidates = orderedInfo,
                                    aiReports = currentAi,
                                    statsById = currentStats,
                                ).toSet()
                                if (aiIds.isNotEmpty()) {
                                    applySelection(aiIds)
                                } else {
                                    dialog.dismiss()
                                    runAiCapabilityFlow(all, forceRefresh = false, autoApplyOnSuccess = true)
                                }
                            }
                            else -> applySelection(emptySet())
                        }
                    }
                    .setNegativeButton(android.R.string.cancel, null),
            )
        }
        // A custom-view dialog has no AlertController list to focus, so move the remote ourselves.
        list.post { if (list.isAttachedToWindow) list.requestFocus() }
    }
    private fun showGroupActions(groupId: Long) = launchWork {
        val group = groups.firstOrNull { it.id == groupId } ?: return@launchWork
        val count = groupProfiles[groupId].orEmpty().size
        val collapsed = TvGroupViewPreferences.isCollapsed(groupId)
        val actions = TvGroupActionCatalog.entries(TvGroupActionState(
            subscription = group.type == GroupType.SUBSCRIPTION,
            selected = group.id == DataStore.selectedGroup,
            collapsed = collapsed,
            profileCount = count))
        var menu: AlertDialog? = null
        val groupRunning = (explicitQualityProgress?.groupId == group.id && testJob?.isActive == true) ||
            ProfileQualityBackgroundManager.isRunning(group.id)
        menu = show(AlertDialog.Builder(requireContext())
            .setTitle(getString(R.string.tv_group_actions_title, group.displayName()))
            .setItems(actions.map { getString(groupActionLabel(it, collapsed, groupRunning)) }.toTypedArray()) { _, index ->
                // A list dialog does not dismiss itself; close it before the action may open another one.
                menu?.dismiss()
                try { runGroupAction(group, actions[index]) } catch (_: Exception) { toast(R.string.tv_operation_failed) }
            }
            .setNegativeButton(android.R.string.cancel, null))
    }
    private fun groupActionLabel(action: TvGroupAction, collapsed: Boolean, groupRunning: Boolean): Int = when (action) {
        TvGroupAction.SELECT -> R.string.tv_group_action_select
        TvGroupAction.CHECK -> if (groupRunning) R.string.tv_group_action_stop_check else R.string.tv_group_action_check
        TvGroupAction.AUTO_CHECK -> R.string.tv_group_action_auto_check
        TvGroupAction.UPDATE -> R.string.tv_group_action_update
        TvGroupAction.SORT -> R.string.tv_group_action_sort
        TvGroupAction.TOGGLE_PROFILES -> if (collapsed) R.string.tv_group_action_expand else R.string.tv_group_action_collapse
        TvGroupAction.RENAME -> R.string.tv_group_action_rename
        TvGroupAction.DELETE -> R.string.tv_group_action_delete
    }
    private fun runGroupAction(group: ProxyGroup, action: TvGroupAction) {
        when (action) {
            TvGroupAction.SELECT -> selectGroupKeepingFocus(group.id)
            TvGroupAction.CHECK -> {
                val runningHere = (explicitQualityProgress?.groupId == group.id && testJob?.isActive == true) ||
                    ProfileQualityBackgroundManager.isRunning(group.id)
                if (runningHere) {
                    testJob?.cancel()
                    ProfileQualityBackgroundManager.stopCurrentCheck()
                    explicitQualityProgress = null
                    refreshCards()
                    toast(R.string.tv_quality_bg_stopped)
                } else {
                    runGroupQuality(group.id)
                }
            }
            TvGroupAction.AUTO_CHECK -> showGroupAutoCheckSettings(group)
            TvGroupAction.UPDATE -> updateSubscription(group.id)
            TvGroupAction.SORT -> showGroupSort(group)
            TvGroupAction.TOGGLE_PROFILES -> toggleGroupCollapsed(group.id)
            TvGroupAction.RENAME -> showGroupRename(group)
            TvGroupAction.DELETE -> confirmGroupDelete(group)
        }
    }
    /**
     * The selected group is pinned first, so choosing it moves the whole row. Focus is restored
     * by explicit row/item ids: the grid's own selection callbacks fire during that reorder and
     * would otherwise leave the user on an unrelated tile.
     */
    private fun selectGroupKeepingFocus(groupId: Long) {
        selectGroup(groupId)
        val rowId = TvGroupRows.row(groupId)
        val targetId = -TvGroupRows.BASE - groupId
        view?.post { restoreFocus(rowId, targetId) }
    }
    /** Collapsing keeps only the group tile visible; the state is per group and persisted. */
    private fun toggleGroupCollapsed(groupId: Long) {
        TvGroupViewPreferences.setCollapsed(groupId, !TvGroupViewPreferences.isCollapsed(groupId))
        refreshCards()
        val rowId = TvGroupRows.row(groupId)
        val targetId = -TvGroupRows.BASE - groupId
        view?.post { restoreFocus(rowId, targetId) }
    }
    private fun showGroupSort(group: ProxyGroup) {
        val orders = TvGroupSort.orders
        show(AlertDialog.Builder(requireContext())
            .setTitle(getString(R.string.tv_group_sort_title, group.displayName()))
            .setSingleChoiceItems(orders.map { getString(groupSortLabel(it)) }.toTypedArray(), TvGroupSort.indexOf(group.order)) { current, index ->
                current.dismiss()
                applyGroupSort(group, orders[index])
            }
            .setNegativeButton(android.R.string.cancel, null))
    }
    private fun groupSortLabel(order: Int): Int = when (order) {
        GroupOrder.BY_NAME -> R.string.tv_group_sort_name
        GroupOrder.BY_DELAY -> R.string.tv_group_sort_delay
        GroupOrder.BY_QUALITY -> R.string.tv_group_sort_quality
        else -> R.string.tv_group_sort_origin
    }
    private fun applyGroupSort(group: ProxyGroup, order: Int) = launchWork {
        if (group.order == order) return@launchWork
        withContext(Dispatchers.IO) { group.order = order; GroupManager.updateGroup(group) }
        toast(getString(R.string.tv_group_sort_applied, getString(groupSortLabel(order))))
        requestSnapshot()
    }
    private fun showGroupRename(group: ProxyGroup) {
        val density = resources.displayMetrics.density
        val input = EditText(requireContext()).apply {
            setText(group.displayName())
            hint = getString(R.string.tv_group_rename_hint)
            textSize = 20f
            filters = arrayOf(android.text.InputFilter.LengthFilter(128))
            setPadding((16 * density).toInt(), (12 * density).toInt(), (16 * density).toInt(), (12 * density).toInt())
        }
        show(AlertDialog.Builder(requireContext())
            .setTitle(R.string.tv_group_rename_title)
            .setView(input)
            .setPositiveButton(R.string.tv_group_action_rename) { _, _ ->
                val name = input.text.toString().trim()
                if (name.isEmpty()) toast(R.string.tv_group_rename_empty)
                else launchWork {
                    withContext(Dispatchers.IO) { group.name = name; GroupManager.updateGroup(group) }
                    requestSnapshot()
                }
            }
            .setNegativeButton(android.R.string.cancel, null))
    }
    private fun confirmGroupDelete(group: ProxyGroup) {
        val profileIds = groupProfiles[group.id].orEmpty().map { it.id }
        if (phase in setOf(TvVpnPhase.CONNECTING, TvVpnPhase.CONNECTED, TvVpnPhase.STOPPING) && activeProfileId() in profileIds) {
            toast(R.string.tv_group_delete_active); return
        }
        show(AlertDialog.Builder(requireContext())
            .setTitle(R.string.tv_group_delete_title)
            .setMessage(getString(R.string.tv_group_delete_message, group.displayName(), profileIds.size))
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.yes) { _, _ -> deleteGroup(group, profileIds) }, true)
    }
    private fun deleteGroup(group: ProxyGroup, profileIds: List<Long>) = launchWork {
        withContext(Dispatchers.IO) { GroupManager.deleteGroup(group.id) }
        TvGroupViewPreferences.forget(listOf(group.id))
        if (DataStore.selectedProxy in profileIds) DataStore.selectedProxy = 0L
        requestSnapshot()
        toast(R.string.tv_group_delete_done)
    }
    /**
     * Interface enumeration runs on the main thread and the connection row is rebuilt on every
     * stats tick, so a short cache keeps the LAN tile cheap without showing a stale network for
     * more than a few seconds after Wi-Fi/Ethernet changes.
     */
    private var lanEntries: List<LanProxyAddress.Entry> = emptyList()
    private var lanEntriesAt = 0L
    private fun currentLanEntries(): List<LanProxyAddress.Entry> {
        val now = SystemClock.elapsedRealtime()
        if (lanEntriesAt == 0L || now - lanEntriesAt > 3_000) {
            lanEntries = LanProxyAddress.find()
            lanEntriesAt = now
        }
        return lanEntries
    }
    /** Read-only card: the dialog lists every address with its interface and how to turn it off. */
    private fun showLanProxyDetails(card: TvLanProxyCard) {
        val lines = card.entries.map { entry ->
            (LanProxyAddress.format(entry.host, card.port) ?: entry.host) + " (${entry.interfaceName})"
        }
        if (lines.isEmpty()) return
        show(AlertDialog.Builder(requireContext())
            .setTitle(R.string.tv_lan_proxy_label)
            .setMessage(getString(R.string.tv_lan_proxy_details, lines.joinToString("\n")))
            .setPositiveButton(android.R.string.ok, null))
    }
    private fun restoreFocus(rowId: Long = focusedRow, targetId: Long = focusedId) {
        if (dialog?.isShowing == true || parentFragmentManager.findFragmentByTag("connection_report")!=null || parentFragmentManager.findFragmentByTag("diagnostic_share")!=null || view == null) return
        val items=when {rowId>=TvGroupRows.BASE -> groupAdapters[rowId-TvGroupRows.BASE]?:actionsAdapter;rowId==ROW_TOOLS->toolsAdapter;rowId==ROW_OPERATIONS->operationsAdapter;rowId==ROW_CONNECTION->connectionAdapter;else->actionsAdapter}
        val ids = (0 until items.size()).map { itemId(items[it]) }
        val index = TvInteractionPolicy.focusIndex(ids, targetId)
        val row=(0 until rowAdapter.size()).indexOfFirst {(rowAdapter[it] as ListRow).headerItem.id==rowId}.coerceAtLeast(0)
        view?.post {
            if (view == null || dialog?.isShowing == true || parentFragmentManager.findFragmentByTag("connection_report")!=null || parentFragmentManager.findFragmentByTag("diagnostic_share")!=null) return@post
            // Browse's three-argument overload unconditionally starts a headers
            // transition and throws when HEADERS_DISABLED. Select through the
            // embedded Rows fragment instead; no headers animation is needed.
            val rows = rowsSupportFragment
            if (rows?.view != null) {
                // Pointer mode owns the viewport until a remote/keyboard key arrives.
                // Delayed DB callbacks must not snap back to the old selected row.
                if (rows.verticalGridView?.isFocusSearchDisabled == true) return@post
                val selection = ListRowPresenter.SelectItemViewHolderTask(index).apply {
                    itemTask = object : Presenter.ViewHolderTask() {
                        override fun run(holder: Presenter.ViewHolder) {
                            if (view == null || dialog?.isShowing == true || parentFragmentManager.findFragmentByTag("connection_report")!=null || parentFragmentManager.findFragmentByTag("diagnostic_share")!=null) return
                            // Selection alone does not grant keyboard focus after a touch-based mode choice.
                            holder.view.isFocusableInTouchMode = true
                            holder.view.requestFocus()
                        }
                    }
                }
                rows.setSelectedPosition(row, false, selection)
            }
            else {
                restoreAfterLoad = true
                setSelectedPosition(row, false)
            }
        }
    }
    private fun show(builder: AlertDialog.Builder, destructive: Boolean = false): AlertDialog {
        dialog?.dismiss()
        return builder.create().also { current ->
            dialog = current
            current.setOnDismissListener { if (dialog === current) { dialog = null; restoreFocus() } }
            if (destructive) current.setOnShowListener { current.getButton(AlertDialog.BUTTON_NEGATIVE)?.requestFocus() }
            current.show()
        }
    }
    private fun handleAction(id: Long) { when (id) {
        TOGGLE -> execute(TvInteractionPolicy.primary(phase, DataStore.selectedProxy, activeProfileId(), serviceReady))
        GROUPS -> chooseGroup()
        ADD_PROFILE -> showImportMethods()
        PROFILE_ACTIONS -> if (DataStore.selectedProxy > 0) openProfileActions(DataStore.selectedProxy) else toast(R.string.tv_choose_profile)
        UPDATE -> updateSubscription()
        SUBSCRIPTION_DIAGNOSTICS -> {
            val record = io.nekohasekai.sagernet.group.SubscriptionUpdateJournal.read(DataStore.selectedGroup)
            val builder = AlertDialog.Builder(requireContext()).setTitle(R.string.subscription_attempt_title)
                .setMessage(io.nekohasekai.sagernet.group.SubscriptionUpdatePresentation.run { record?.let { report(requireContext(), it) } ?: details(requireContext(), null) })
                .setPositiveButton(android.R.string.ok, null)
            if (record != null) builder.setNeutralButton(R.string.subscription_attempt_share) { _, _ ->
                io.nekohasekai.sagernet.group.SubscriptionUpdatePresentation.share(requireContext(), record)
            }
            val current = show(builder)
            io.nekohasekai.sagernet.group.SubscriptionUpdatePresentation.focusClose(current)
        }
        MORE -> showImportMethods()
        BYEDPI_STANDALONE -> launchWork {
            val targetGroup = DataStore.selectedGroup.takeIf { it > 0L } ?: SagerDatabase.groupDao.allGroups().firstOrNull()?.id ?: 1L
            val created = io.nekohasekai.sagernet.byedpi.ByeDpiUiHelper.createOrGetStandaloneProfile(requireContext(), targetGroup)
            selectProfile(created.id)
            openProfileActions(created.id)
        }
        CLI_CONSOLE -> startActivity(Intent(requireContext(), io.nekohasekai.sagernet.ui.diagnostics.CliConsoleActivity::class.java))
        RU_PROTECTION -> {
            val isOn = DataStore.ruProtection
            val stateLabel = getString(if (isOn) R.string.wizard_state_on else R.string.wizard_state_off)
            var ruMenu: AlertDialog? = null
            ruMenu = show(
                AlertDialog.Builder(requireContext())
                    .setTitle(R.string.ru_protection_tv_tile_title)
                    .setItems(
                        arrayOf(
                            getString(R.string.ru_protection_action_toggle, stateLabel),
                            getString(R.string.ru_protection_action_wizard),
                            getString(R.string.ru_protection_action_help),
                        ),
                    ) { _, which ->
                        ruMenu?.dismiss()
                        when (which) {
                            0 -> launchWork {
                                val next = !DataStore.ruProtection
                                val count = withContext(Dispatchers.IO) {
                                    io.nekohasekai.sagernet.bg.RuProtectionManager.setEnabled(
                                        next,
                                        requireContext(),
                                        reloadIfRunning = true,
                                    )
                                }
                                requestSnapshot()
                                toast(
                                    if (next) getString(R.string.ru_protection_enabled_toast, count)
                                    else getString(R.string.ru_protection_disabled_toast),
                                )
                            }
                            1 -> io.nekohasekai.sagernet.ui.SetupWizardUi.openMainWizardDialog(requireActivity()) {
                                requestSnapshot()
                            }
                            2 -> io.nekohasekai.sagernet.ui.SetupWizardUi.showSettingHelpDialog(
                                requireActivity(),
                                io.nekohasekai.sagernet.Key.RU_PROTECTION,
                            ) {
                                io.nekohasekai.sagernet.ui.SetupWizardUi.openMainWizardDialog(requireActivity()) {
                                    requestSnapshot()
                                }
                            }
                        }
                    }
                    .setNegativeButton(android.R.string.cancel, null),
            )
        }
        EXIT_VPS -> io.nekohasekai.sagernet.ui.RuExitAndMonitorUiHelper.openExitVpsDialog(requireActivity()) { requestSnapshot() }
        APP_MONITOR -> startActivity(Intent(requireContext(), io.nekohasekai.sagernet.ui.AppMonitorActivity::class.java))
        APP_UPDATE -> handleAppUpdateTile()
        AUTO_FAILOVER -> showAutoFailover()
        TV_OVERLAY -> TvOverlayUiHelper.openSettingsDialog(requireActivity()) { refreshConnectionCards() }
        PHONE_MODE -> switchPhoneMode()
        FULL_TOOLS -> showAllFunctions()
        HOME -> openHome()
        YOUTUBE -> openYoutube()
        YOUTUBE_RESTART -> restartYoutube()
        RESTART_APP -> io.nekohasekai.sagernet.ui.AppLifecycleActions.confirm(requireActivity(), true)
        CLOSE_APP -> io.nekohasekai.sagernet.ui.AppLifecycleActions.confirm(requireActivity(), false)
        STATUS -> showConnectionDiagnostics()
        DIAGNOSTICS -> showConnectionDiagnostics()
    } }

    internal fun performMcpUiAction(action: String, idArg: Long): Boolean {
        if (!isAdded || view == null) return false
        return when (action) {
            "refresh_ui" -> { requestSnapshot(); true }
            "open_tv_overlay_dialog" -> { handleAction(TV_OVERLAY); true }
            "open_auto_failover_dialog" -> { handleAction(AUTO_FAILOVER); true }
            "open_app_update" -> { handleAction(APP_UPDATE); true }
            "open_all_functions" -> { handleAction(FULL_TOOLS); true }
            "open_diagnostics" -> { showConnectionDiagnostics(); true }
            "open_lan_mcp" -> { openFullScreen(R.id.nav_remote_diagnostics); true }
            "open_cli" -> { handleAction(CLI_CONSOLE); true }
            "open_app_monitor" -> { handleAction(APP_MONITOR); true }
            "open_exit_vps" -> { handleAction(EXIT_VPS); true }
            "open_settings" -> { openFullScreen(R.id.nav_settings); true }
            "open_profile_actions" -> {
                val targetId = idArg.takeIf { it > 0L } ?: DataStore.selectedProxy
                if (targetId > 0L) openProfileActions(targetId) else return false
                true
            }
            "open_group_actions" -> {
                val targetGroup = idArg.takeIf { it > 0L } ?: DataStore.selectedGroup
                if (targetGroup > 0L) showGroupActions(targetGroup) else return false
                true
            }
            "open_byedpi_dialog" -> {
                val targetId = idArg.takeIf { it > 0L } ?: DataStore.selectedProxy
                if (targetId <= 0L) return false
                launchWork {
                    val entity = withContext(Dispatchers.IO) { ProfileManager.getProfile(targetId) } ?: return@launchWork
                    io.nekohasekai.sagernet.byedpi.ByeDpiUiHelper.openProfileByeDpiDialog(
                        activity = requireActivity(),
                        entity = entity,
                        isActiveProfile = targetId == activeProfileId() && phase in setOf(TvVpnPhase.CONNECTING, TvVpnPhase.CONNECTED),
                    ) { requestSnapshot() }
                }
                true
            }
            "click_tv_tile" -> {
                if (idArg <= 0L) return false
                handleAction(idArg)
                true
            }
            else -> false
        }
    }
    private fun showConnectionDiagnostics() {
        if(!isAdded||view==null)return
        val profile=if(phase==TvVpnPhase.CONNECTED)activeProfileId() else DataStore.selectedProxy
        val record=io.nekohasekai.sagernet.ui.diagnostics.ConnectionDiagnosticJournal.read(profile)
        val counters=phase==TvVpnPhase.CONNECTED&&statsAt>0L
        val ext=extendedReport?.takeIf {it.profile==profile}
        val report=io.nekohasekai.sagernet.ui.diagnostics.ConnectionDiagnosticReport.text(requireContext(),record,
            if(counters)stats.txTotal else null,if(counters)stats.rxTotal else null,ext)
        io.nekohasekai.sagernet.ui.diagnostics.DiagnosticDialog.open(parentFragmentManager,report+(ext?.let {"\n\n"+it.text(requireContext())}?:""),phase==TvVpnPhase.CONNECTED,profile>0,
            io.nekohasekai.sagernet.ui.diagnostics.ConnectionDiagnosticReport.offlineText(record,ext),
            probeTargets = profile > 0)
    }
    fun handlePlayPause() = execute(TvInteractionPolicy.media(phase, DataStore.selectedProxy, serviceReady))
    fun showFocusedActions() {
        if (focusedRow>=TvGroupRows.BASE && focusedId>0) openProfileActions(focusedId)
        else if (DataStore.selectedProxy > 0) openProfileActions(DataStore.selectedProxy)
        else showImportMethods()
    }
    private fun execute(command: TvVpnCommand, bypassDebounce: Boolean = false) {
        if (command == TvVpnCommand.NONE) { toast(if (DataStore.selectedProxy == 0L) R.string.tv_choose_profile else if (phase == TvVpnPhase.CONNECTED && DataStore.selectedProxy == activeProfileId()) R.string.tv_connected else R.string.tv_wait); return }
        val now = SystemClock.elapsedRealtime()
        if (!bypassDebounce && now - lastCommand < 750) return
        lastCommand = now
        when (command) {
            TvVpnCommand.START -> connect.launch(null)
            TvVpnCommand.STOP -> SagerNet.stopService()
            TvVpnCommand.RELOAD -> SagerNet.reloadService()
            else -> Unit
        }
    }
    private fun selectProfile(id: Long) {
        if (!TvInteractionPolicy.canSelect(phase)) { toast(R.string.tv_wait); return }
        val card=groupProfiles.values.asSequence().flatten().firstOrNull {it.id==id} ?: return
        val old = DataStore.selectedProxy
        DataStore.selectedProxy = id
        DataStore.selectedGroup=card.groupId;profiles=groupProfiles[card.groupId].orEmpty()
        selectedName=card.name
        io.nekohasekai.sagernet.ui.diagnostics.DiagnosticTimeline.recordAsync(
            stage = "UI_PROFILE_SELECT",
            code = "SELECT",
            profileId = id,
            detail = "${card.name} (prev=$old)",
            process = "ui",
        )
        refreshCards()
        launchWork { withContext(Dispatchers.IO) { ProfileManager.postUpdate(old, true); ProfileManager.postUpdate(id, true) } }
    }
    private fun selectGroup(id: Long) {
        if(groups.none {it.id==id})return
        DataStore.selectedGroup=id;profiles=groupProfiles[id].orEmpty();refreshCards()
        io.nekohasekai.sagernet.ui.diagnostics.DiagnosticTimeline.recordAsync(
            stage = "UI_GROUP_SELECT",
            code = "SELECT",
            detail = "group=$id",
            process = "ui",
        )
        // Browsing another group never reloads or switches the active VPN.
    }
    private fun chooseGroup() {
        if (groups.isEmpty()) { requestSnapshot(); return }
        val choices = groups.toList()
        val checked = choices.indexOfFirst { it.id == DataStore.selectedGroup }
        show(AlertDialog.Builder(requireContext()).setTitle(R.string.tv_groups)
            .setSingleChoiceItems(choices.map { it.displayName() }.toTypedArray(), checked) { current, index ->
                selectGroup(choices[index].id);current.dismiss()
            }.setNegativeButton(android.R.string.cancel, null))
    }
    private fun updateSubscription(groupId: Long = DataStore.selectedGroup) {
        val group = groups.firstOrNull { it.id == groupId }
        if (group?.type != GroupType.SUBSCRIPTION) { toast(R.string.tv_not_subscription); return }
        if (GroupUpdater.updating.contains(group.id) || subscriptionJob?.isActive == true) { toast(R.string.tv_updating); return }
        updateDeclined = false
        updateFailureShown = false
        subscriptionJob = viewLifecycleOwner.lifecycleScope.launch {
            try {
                val result = withContext(Dispatchers.IO) { GroupUpdater.executeUpdate(group, true, subscriptionInterface) }
                if (!updateDeclined) {
                    if (result) toast(R.string.tv_updated)
                    else if (!updateFailureShown) showSubscriptionFailure(null)
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) { showSubscriptionFailure(error.message) }
            finally { requestSnapshot() }
        }
    }
    private fun showSubscriptionFailure(message: String?) {
        if (!isAdded || view == null || !viewLifecycleOwner.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) return
        updateFailureShown = true
        val current = show(AlertDialog.Builder(requireContext())
            .setTitle(R.string.subscription_failure_title)
            .setMessage(io.nekohasekai.sagernet.group.SubscriptionFailurePresentation.message(requireContext(), message))
            .setPositiveButton(android.R.string.ok, null))
        current.getButton(AlertDialog.BUTTON_POSITIVE)?.requestFocus()
    }
    private val subscriptionInterface = object : GroupManager.Interface {
        override suspend fun confirm(message: String): Boolean = withContext(Dispatchers.Main) {
            suspendCancellableCoroutine { continuation ->
                val current = show(AlertDialog.Builder(requireContext()).setTitle(R.string.confirm).setMessage(message)
                    .setPositiveButton(R.string.yes) { _, _ -> if (continuation.isActive) continuation.resume(true) }
                    .setNegativeButton(R.string.no) { _, _ -> updateDeclined = true; if (continuation.isActive) continuation.resume(false) }
                    .setOnCancelListener { updateDeclined = true; if (continuation.isActive) continuation.resume(false) }, true)
                continuation.invokeOnCancellation { current.window?.decorView?.post { current.dismiss() } }
            }
        }
        override suspend fun alert(message: String) { withContext(Dispatchers.Main) { toast(message) } }
        override suspend fun onUpdateSuccess(group: ProxyGroup, changed: Int, added: List<String>, updated: Map<String, String>, deleted: List<String>, duplicate: List<String>, byUser: Boolean) { requestSnapshot() }
        override suspend fun onUpdateFailure(group: ProxyGroup, message: String) { withContext(Dispatchers.Main) { showSubscriptionFailure(message) } }
    }
    private fun openProfileActions(id: Long) = launchWork {
        if (!serviceReady) { toast(R.string.tv_wait); return@launchWork }
        val entity = withContext(Dispatchers.IO) { ProfileManager.getProfile(id) } ?: return@launchWork
        val options = mutableListOf<Pair<Int, () -> Unit>>()
        if (id == activeProfileId() && phase in setOf(TvVpnPhase.CONNECTING, TvVpnPhase.CONNECTED)) options.add(R.string.tv_stop to { execute(TvVpnCommand.STOP) })
        options.add(R.string.tv_select_only to { selectProfile(id) })
        options.add(R.string.tv_connect_profile to {
            if (TvInteractionPolicy.canSelect(phase)) { selectProfile(id); execute(TvInteractionPolicy.connectOnly(phase, id, activeProfileId(), serviceReady)) } else toast(R.string.tv_wait)
        })
        options.add(R.string.tv_profile_check_now to { checkSingleProfile(entity) })
        options.add(R.string.diagnostic_probe_targets_btn to { runTargetReachabilityProbe(id) })
        if (io.nekohasekai.sagernet.byedpi.ByeDpiPresets.supportsByeDpiBean(runCatching { entity.requireBean() }.getOrNull())) {
            options.add(R.string.byedpi_profile_action to {
                io.nekohasekai.sagernet.byedpi.ByeDpiUiHelper.openProfileByeDpiDialog(
                    activity = requireActivity(),
                    entity = entity,
                    isActiveProfile = id == activeProfileId() && phase in setOf(TvVpnPhase.CONNECTING, TvVpnPhase.CONNECTED),
                ) { requestSnapshot() }
            })
        }
        if (entity.type != ProxyEntity.TYPE_CHAIN) {
            val isCurrentExitVps = DataStore.globalExitProxyEnabled && DataStore.globalExitProxy == id
            val exitVpsLabel = if (isCurrentExitVps) {
                R.string.global_exit_vps_unset_action
            } else {
                R.string.global_exit_vps_set_action
            }
            options.add(exitVpsLabel to {
                io.nekohasekai.sagernet.ui.RuExitAndMonitorUiHelper.toggleProfileAsExitVps(requireActivity(), entity) {
                    requestSnapshot()
                }
            })
        }
        options.add(R.string.tv_details to {
            val qualitySummary = ProfileQualityStore.formatSummary(requireContext(), entity)
            val byeStatus = io.nekohasekai.sagernet.byedpi.ByeDpiProfileStore.formatStatusLabel(entity.id, entity)
            val detailBody = buildString {
                append(entity.displayType()).append("\n")
                append(entity.requireBean().serverAddress).append(":").append(entity.requireBean().serverPort)
                if (byeStatus != null) append("\n").append(byeStatus)
                append("\n\n").append(qualitySummary)
            }
            show(AlertDialog.Builder(requireContext())
                .setTitle(entity.displayName())
                .setMessage(detailBody)
                .setPositiveButton(android.R.string.ok, null))
        })
        options.add(R.string.edit to {
            if (TvInteractionPolicy.canMutate(id, activeProfileId(), phase)) {
                val subscription = groups.firstOrNull { it.id == entity.groupId }?.type == GroupType.SUBSCRIPTION
                try { startActivity(entity.settingIntent(requireContext(), subscription)) } catch (_: Exception) { toast(R.string.tv_operation_failed) }
            } else toast(R.string.tv_stop_before_edit)
        })
        options.add(R.string.tv_share_qr to { launchWork {
            val link = withContext(Dispatchers.IO) { try { entity.toStdLink() } catch (_: Exception) { "" } }
            if (link.isBlank()) toast(R.string.tv_share_unsupported)
            else QRCodeDialog(link, entity.displayName().orEmpty()).show(parentFragmentManager, "tv_profile_qr")
        } })
        options.add(R.string.delete to {
            if (!TvInteractionPolicy.canMutate(id, activeProfileId(), phase)) toast(R.string.tv_stop_before_edit)
            else show(AlertDialog.Builder(requireContext()).setTitle(R.string.delete).setMessage(getString(R.string.tv_delete_confirm, entity.displayName()))
                .setNegativeButton(android.R.string.cancel, null).setPositiveButton(R.string.yes) { _, _ -> launchWork {
                    if (!TvInteractionPolicy.canMutate(id, activeProfileId(), phase)) { toast(R.string.tv_stop_before_edit); return@launchWork }
                    withContext(Dispatchers.IO) { ProfileManager.deleteProfile(entity.groupId, id) }; requestSnapshot()
                } }, true)
        })
        options.add(R.string.tv_move_up to { moveProfile(entity, -1) })
        options.add(R.string.tv_move_down to { moveProfile(entity, 1) })
        show(AlertDialog.Builder(requireContext()).setTitle(entity.displayName()).setItems(options.map { getString(it.first) }.toTypedArray()) { _, index -> try { options[index].second() } catch (_: Exception) { toast(R.string.tv_operation_failed) } })
    }
    private fun moveProfile(entity: ProxyEntity, offset: Int) = launchWork {
        val group = groups.firstOrNull { it.id == entity.groupId }
        if (group?.order != GroupOrder.ORIGIN) { toast(R.string.tv_order_unavailable); return@launchWork }
        withContext(Dispatchers.IO) {
            val ordered = SagerDatabase.proxyDao.getByGroup(entity.groupId)
            val index = ordered.indexOfFirst { it.id == entity.id }; val target = index + offset
            if (index >= 0 && target in ordered.indices) {
                val first = ordered[index]; val second = ordered[target]; val order = first.userOrder
                first.userOrder = second.userOrder; second.userOrder = order
                ProfileManager.updateProfile(listOf(first, second)); GroupManager.postReload(entity.groupId)
            }
        }
        requestSnapshot()
    }
    private fun showPhoneImport() { parentFragmentManager.beginTransaction().replace(R.id.tv_container, QrCodeTransferFragment()).addToBackStack("phone_import").commit() }
    private fun showSendMethods() {
        val options = arrayOf(R.string.tv_send_group_qr, R.string.tv_send_profile_qr)
        show(AlertDialog.Builder(requireContext()).setTitle(R.string.tv_send_choice)
            .setItems(options.map { getString(it) }.toTypedArray()) { _, index ->
                if (index == 0) {
                    parentFragmentManager.beginTransaction().replace(R.id.tv_container, QrCodeTransferFragment().apply {
                        arguments = Bundle().apply { putBoolean("outgoing", true); putLong("group_id", DataStore.currentGroupId()) }
                    }).addToBackStack("send_group").commit()
                } else if (DataStore.selectedProxy <= 0) toast(R.string.tv_choose_profile)
                else launchWork {
                    val entity = withContext(Dispatchers.IO) { ProfileManager.getProfile(DataStore.selectedProxy) }
                    val link = withContext(Dispatchers.IO) { runCatching { entity?.toStdLink().orEmpty() }.getOrDefault("") }
                    if (link.isBlank() || entity?.haveLink() != true) toast(R.string.tv_share_unsupported)
                    else QRCodeDialog(link, entity.displayName().orEmpty()).show(parentFragmentManager, "send_profile_qr")
                }
            }.setNegativeButton(android.R.string.cancel, null))
    }
    private fun showImportMethods() {
        val entries = TvProfileAddCatalog.entries(requireContext())
        show(AlertDialog.Builder(requireContext()).setTitle(R.string.add_profile)
            .setItems(entries.map { it.title }.toTypedArray()) { _, index ->
                when (entries[index].id) {
                    TvProfileAddCatalog.PHONE -> showPhoneImport()
                    TvProfileAddCatalog.SEND -> showSendMethods()
                    TvProfileAddCatalog.URL -> showUrlImport()
                    R.id.action_import_clipboard -> {
                        val text = SagerNet.getClipboardText()
                        if (text.isBlank()) toast(R.string.tv_clipboard_empty) else importText(text)
                    }
                    R.id.action_import_file -> importFile.launch("*/*")
                    R.id.action_gateway_proxy -> startActivity(Intent(requireContext(), MainActivity::class.java)
                        .putExtra("tv_tools", true).putExtra("tv_destination", R.id.nav_lan_discovery).putExtra("gateway_quick", true))
                    R.id.action_lan_discovery -> openFullScreen(R.id.nav_lan_discovery)
                    TvProfileAddCatalog.MANUAL -> showManualEditor()
                    R.id.action_scan_qr_code -> parentFragmentManager.beginTransaction()
                        .replace(R.id.tv_container, TvScannerFragment()).addToBackStack("qr_scan").commit()
                }
            }.setNegativeButton(android.R.string.cancel, null))
    }
    private fun importText(text: String) = launchWork {
        val count = withContext(Dispatchers.IO) { TvProfileImporter.importProfiles(text) }
        toast(getString(R.string.tv_import_count, count)); requestSnapshot()
    }
    private fun showUrlImport() {
        val input = EditText(requireContext()).apply { hint = getString(R.string.tv_url_hint); textSize = 20f; inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_URI; val density = resources.displayMetrics.density; setPadding((16 * density).toInt(), (12 * density).toInt(), (16 * density).toInt(), (12 * density).toInt()) }
        show(AlertDialog.Builder(requireContext()).setTitle(R.string.tv_url).setView(input).setPositiveButton(R.string.tv_import) { _, _ ->
            val text = input.text.toString().trim()
            if (text.isBlank()) { toast(R.string.tv_url_required); return@setPositiveButton }
            val uri = Uri.parse(text)
            when (uri.scheme) {
                "sn", "clash" -> startActivity(Intent(requireContext(), MainActivity::class.java).apply { action = Intent.ACTION_VIEW; data = uri; putExtra("force_phone_mode", true) })
                "http", "https" -> launchWork { val count = withContext(Dispatchers.IO) { TvProfileImporter.importSubscription(text) }; toast(getString(R.string.tv_import_count, count)); requestSnapshot() }
                else -> importText(text)
            }
        }.setNeutralButton(R.string.tv_import_phone) { _, _ -> showPhoneImport() }.setNegativeButton(android.R.string.cancel, null))
    }
    private fun showManualEditor() {
        val entries = io.nekohasekai.sagernet.ui.ProfileCreationActions.manualEntries(requireContext())
        show(AlertDialog.Builder(requireContext()).setTitle(R.string.add_profile_methods_manual_settings)
            .setItems(entries.map { it.title }.toTypedArray()) { _, index ->
                val intent = requireNotNull(io.nekohasekai.sagernet.ui.ProfileCreationActions.intent(requireContext(), entries[index].id))
                DataStore.selectedGroup = DataStore.selectedGroupForImport()
                startActivity(intent)
            }.setNegativeButton(android.R.string.cancel, null))
    }
    private fun switchPhoneMode() {
        show(AlertDialog.Builder(requireContext()).setTitle(R.string.tv_phone_mode).setMessage(R.string.tv_phone_confirm)
            .setPositiveButton(R.string.yes) { _, _ ->
                TvUiPreferences.phoneMode = true
                startActivity(Intent(requireContext(), MainActivity::class.java).apply { addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP); putExtra("force_phone_mode", true) })
                requireActivity().finish()
            }.setNegativeButton(android.R.string.cancel, null))
    }
    internal fun updateTraffic(value: io.nekohasekai.sagernet.aidl.SpeedDisplayData) {
        stats = value.copy(); statsAt = SystemClock.elapsedRealtime(); refreshConnectionCards();maybeAutoCheck()
    }
    private fun syncHealthSession() {
        val network=SagerNet.underlyingNetwork
        val changed=healthSession.sync(serviceReady&&phase==TvVpnPhase.CONNECTED,activeProfileId(),
            "$serviceEpoch:$network")
        if(changed){healthJob?.cancel();extendedJob?.cancel();extendedReport=null;health="";healthResult=null;refreshConnectionCards()}
        // Deliberately no resetFailoverChain() here. The underlying-network callback keeps
        // reporting a new identity while failover reconnects the VPN, and every such reset wiped
        // the tried set: the walk then reconnected a profile that had just failed, before the
        // circle was finished. The chain is reset by a manual choice, a settings change, or a
        // success that proved stable.
    }
    private fun maybeAutoCheck() {
        if (view == null || !isResumed) return
        syncHealthSession()
        val activeId = activeProfileId()
        if (phase == TvVpnPhase.CONNECTED && serviceReady && healthResult == null && activeId > 0L) {
            val saved = io.nekohasekai.sagernet.ui.diagnostics.ConnectionDiagnosticJournal.read(activeId)
            if (saved != null &&
                saved.stage == io.nekohasekai.sagernet.ui.diagnostics.DiagnosticStage.URL_TEST &&
                System.currentTimeMillis() - saved.at <= 15_000L
            ) {
                val restored = io.nekohasekai.sagernet.group.ConnectionTestResult(
                    profileId = activeId,
                    attemptedAt = saved.at,
                    elapsedMs = saved.elapsed ?: -1,
                    category = saved.category
                )
                healthResult = restored
                health = io.nekohasekai.sagernet.group.ConnectionTestPresentation.summary(requireContext(), restored)
                refreshConnectionCards()
            }
        }
    }
    private fun runExtendedDiagnostics() {
        if(view==null||!isResumed||extendedJob?.isActive==true||DataStore.runningTest){toast(R.string.tv_wait);return}
        val id=if(phase==TvVpnPhase.CONNECTED)activeProfileId() else DataStore.selectedProxy
        if(id<=0){toast(R.string.tv_choose_profile);return}
        DataStore.runningTest=true
        val progress=show(AlertDialog.Builder(requireContext()).setTitle(R.string.diagnostic_extended)
            .setMessage(R.string.diagnostic_extended_scope).setNegativeButton(android.R.string.cancel){_,_->extendedJob?.cancel()})
        progress.setOnCancelListener {extendedJob?.cancel()}
        progress.getButton(AlertDialog.BUTTON_NEGATIVE)?.apply {isFocusableInTouchMode=true;requestFocus()}
        extendedJob=viewLifecycleOwner.lifecycleScope.launch {
            val start=SystemClock.elapsedRealtime();var stage="CONFIG_COMPATIBILITY"
            val ticker=launch {while(isActive){progress.setMessage(getString(R.string.diagnostic_extended_progress,io.nekohasekai.sagernet.ui.diagnostics.DiagnosticPresentation.stage(requireContext(),stage),(SystemClock.elapsedRealtime()-start)/1000)+"\n\n"+getString(R.string.diagnostic_extended_scope));delay(250)}}
            try {
                val entity=withContext(Dispatchers.IO){ProfileManager.getProfile(id)}?:return@launch
                val fingerprint=io.nekohasekai.sagernet.fmt.KryoConverters.serialize(entity.requireBean())
                val report=extendedProbe(requireContext().applicationContext,entity){stage=it}
                ensureActive()
                val fresh=withContext(Dispatchers.IO){ProfileManager.getProfile(id)}
                if(fresh==null||!fingerprint.contentEquals(io.nekohasekai.sagernet.fmt.KryoConverters.serialize(fresh.requireBean()))||
                    id!=(if(phase==TvVpnPhase.CONNECTED)activeProfileId() else DataStore.selectedProxy)){
                    toast(R.string.tv_quality_changed);return@launch
                }
                extendedReport=report;progress.dismiss();showConnectionDiagnostics()
            } catch(e: CancellationException){if(e is TimeoutCancellationException)toast(R.string.tv_quality_incomplete) else throw e}
            catch(_: Exception){toast(R.string.tv_quality_incomplete)}
            finally {ticker.cancel();DataStore.runningTest=false;if(progress.isShowing)progress.dismiss()}
        }
    }

    private fun testActiveConnection(automatic: Boolean=false) {
        if(view==null||!isResumed||phase!=TvVpnPhase.CONNECTED||healthJob?.isActive==true) {
            if(!automatic)toast(R.string.tv_wait);return
        }
        val service=connection.service?:run {if(!automatic)toast(R.string.tv_unavailable);return}
        syncHealthSession()
        val token=healthSession.begin(force=!automatic)?:return
        val testedProfile=token.profile
        health=getString(R.string.tv_health_checking);healthResult=null;checkStartedAt=SystemClock.elapsedRealtime()
        if(!automatic) {
            val builder=AlertDialog.Builder(requireContext())
            val themed=builder.context
            checkProgress=android.widget.TextView(themed).apply {id=R.id.diagnostic_check_progress_text;text=checkingLabel();textSize=18f;setPadding(24,16,24,16)}
            val body=android.widget.LinearLayout(themed).apply {
                orientation=android.widget.LinearLayout.VERTICAL
                addView(android.widget.ProgressBar(themed));addView(checkProgress)
            }
            checkDialog=show(builder.setTitle(R.string.network_test_title).setView(body)
                .setNegativeButton(android.R.string.cancel) {_,_->healthJob?.cancel()})
            checkDialog?.setOnCancelListener {healthJob?.cancel()}
            checkDialog?.getButton(AlertDialog.BUTTON_NEGATIVE)?.apply {isFocusableInTouchMode=true;requestFocus()}
        }
        healthJob=viewLifecycleOwner.lifecycleScope.launch {
            val ticker=launch {
                while(isActive) {checkProgress?.text=checkingLabel();refreshConnectionCards();delay(250)}
            }
            try {
                var result=io.nekohasekai.sagernet.group.BoundedConnectionCheck.shared.check(testedProfile) {
                    io.nekohasekai.sagernet.group.ConnectionTestResult.decode(service.testConnectionReport())
                        ?:io.nekohasekai.sagernet.group.ConnectionTestResult(testedProfile,System.currentTimeMillis(),-1,
                            io.nekohasekai.sagernet.group.SubscriptionFailureCategory.UNKNOWN)
                }
                ensureActive()
                if(result.profileId!=testedProfile)result=io.nekohasekai.sagernet.group.ConnectionTestResult(testedProfile,System.currentTimeMillis(),-1,
                    io.nekohasekai.sagernet.group.SubscriptionFailureCategory.CHANGED)
                if(phase==TvVpnPhase.CONNECTED&&activeProfileId()==testedProfile&&healthSession.finish(token)) {
                    healthResult=result
                    saveCheckResult(result)
                    io.nekohasekai.sagernet.group.ConnectionTestPresentation.save(result)
                    health=io.nekohasekai.sagernet.group.ConnectionTestPresentation.summary(requireContext(),result)
                    if(!automatic&&isResumed) {
                        checkDialog?.dismiss();checkDialog=null
                        showConnectionDiagnostics()
                    }
                }
            } catch(cancelled: CancellationException) {if(healthSession.finish(token))health=getString(R.string.diagnostic_check_cancelled);throw cancelled}
            catch(error: Exception) {
                if(phase==TvVpnPhase.CONNECTED&&activeProfileId()==testedProfile&&healthSession.finish(token)) {
                    val result=io.nekohasekai.sagernet.group.ConnectionTestResult(testedProfile,System.currentTimeMillis(),-1,
                        io.nekohasekai.sagernet.group.SubscriptionFailureCategory.fromThrowable(error))
                    healthResult=result;saveCheckResult(result);io.nekohasekai.sagernet.group.ConnectionTestPresentation.save(result)
                    health=io.nekohasekai.sagernet.group.ConnectionTestPresentation.summary(requireContext(),result)
                }
            } finally {
                ticker.cancel();checkStartedAt=0L;checkProgress=null
                checkDialog?.dismiss();checkDialog=null
                if(view!=null&&isAdded)view?.post {if(view!=null&&isAdded)refreshConnectionCards()}
            }
        }
        refreshConnectionCards()
    }
    /**
     * Auto-failover state lives in :bg ([BaseService]) so the 10-second confirmed probe cycle runs
     * identically in foreground UI and background apps; UI edits and manual choices reset it via AIDL.
     */
    private fun resetFailoverChain() {
        launchWork {
            withContext(Dispatchers.IO) {
                runCatching { connection.service?.resetFailoverChain() }
            }
        }
    }
    private fun checkingLabel()=getString(R.string.diagnostic_check_progress,
        ((SystemClock.elapsedRealtime()-checkStartedAt).coerceAtLeast(0)/1000).toInt(),
        (io.nekohasekai.sagernet.group.BoundedConnectionCheck.LIMIT_MS/1000).toInt())
    private fun saveCheckResult(result: io.nekohasekai.sagernet.group.ConnectionTestResult) {
        val previous=io.nekohasekai.sagernet.ui.diagnostics.ConnectionDiagnosticJournal.read(result.profileId)
        val record=previous?.copy(at=result.attemptedAt,stage=io.nekohasekai.sagernet.ui.diagnostics.DiagnosticStage.URL_TEST,
            category=result.category,elapsed=result.elapsedMs)
            ?:io.nekohasekai.sagernet.ui.diagnostics.ConnectionDiagnostic(result.profileId,result.attemptedAt,
                io.nekohasekai.sagernet.ui.diagnostics.DiagnosticStage.URL_TEST,result.category,elapsed=result.elapsedMs)
        io.nekohasekai.sagernet.ui.diagnostics.ConnectionDiagnosticJournal.write(record)
    }
    private fun bytes(value: Long): String = android.text.format.Formatter.formatFileSize(requireContext(), value.coerceAtLeast(0))
    internal fun openHome() {
        try { startActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        catch (_: android.content.ActivityNotFoundException) { requireActivity().moveTaskToBack(true) }
    }
    private fun findYoutubeIntent(): Intent? {
        val pm = requireContext().packageManager
        return listOf("com.google.android.youtube.tv", "com.google.android.youtube")
            .firstNotNullOfOrNull { pm.getLeanbackLaunchIntentForPackage(it) ?: pm.getLaunchIntentForPackage(it) }
    }
    internal fun openYoutube() {
        val intent = findYoutubeIntent() ?: run { toast(R.string.tv_youtube_missing); return }
        try { startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        catch (_: android.content.ActivityNotFoundException) { toast(R.string.tv_youtube_missing) }
    }
    internal fun restartYoutube() {
        val intent = findYoutubeIntent() ?: run { toast(R.string.tv_youtube_missing); return }
        toast(R.string.tv_youtube_restarting)
        launchWork {
            withContext(Dispatchers.IO) {
                val am = requireContext().getSystemService(android.content.Context.ACTIVITY_SERVICE) as? android.app.ActivityManager
                listOf("com.google.android.youtube.tv", "com.google.android.youtube").forEach { pkg ->
                    runCatching { am?.killBackgroundProcesses(pkg) }
                }
            }
            delay(250)
            intent.addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED
            )
            try { startActivity(intent) }
            catch (_: android.content.ActivityNotFoundException) { toast(R.string.tv_youtube_missing) }
        }
    }
    private fun buildUpdateTilePresentation(
        snapshot: io.nekohasekai.sagernet.ui.update.AutoUpdateSnapshot,
    ): UpdateTilePresentation {
        val currentCode = BuildConfig.VERSION_CODE.toLong()
        return when {
            snapshot.phase == io.nekohasekai.sagernet.ui.update.AutoUpdatePhase.READY && snapshot.hasNewerVersion(currentCode) -> {
                val sizeText = android.text.format.Formatter.formatShortFileSize(requireContext(), snapshot.apkSize)
                UpdateTilePresentation(
                    title = getString(R.string.tv_update_ready_title, snapshot.version),
                    subtitle = getString(R.string.tv_update_ready_subtitle, sizeText),
                    highlighted = true,
                    iconTint = android.graphics.Color.rgb(56, 189, 248),
                )
            }
            snapshot.phase == io.nekohasekai.sagernet.ui.update.AutoUpdatePhase.DOWNLOADING && snapshot.hasNewerVersion(currentCode) -> {
                val done = android.text.format.Formatter.formatShortFileSize(requireContext(), snapshot.downloadedBytes)
                val total = android.text.format.Formatter.formatShortFileSize(requireContext(), snapshot.totalBytes)
                UpdateTilePresentation(
                    title = getString(R.string.tv_update_downloading_title, snapshot.version),
                    subtitle = getString(R.string.tv_update_downloading_subtitle, snapshot.progressPercent(), done, total),
                    highlighted = true,
                    iconTint = android.graphics.Color.rgb(251, 191, 36),
                )
            }
            snapshot.phase == io.nekohasekai.sagernet.ui.update.AutoUpdatePhase.CHECKING -> UpdateTilePresentation(
                title = getString(R.string.menu_app_updates),
                subtitle = getString(R.string.tv_update_checking_subtitle),
                highlighted = false,
                iconTint = null,
            )
            snapshot.phase == io.nekohasekai.sagernet.ui.update.AutoUpdatePhase.AVAILABLE && snapshot.hasNewerVersion(currentCode) -> UpdateTilePresentation(
                title = getString(R.string.tv_update_available_title, snapshot.version),
                subtitle = getString(R.string.tv_update_available_subtitle),
                highlighted = true,
                iconTint = android.graphics.Color.rgb(56, 189, 248),
            )
            snapshot.phase == io.nekohasekai.sagernet.ui.update.AutoUpdatePhase.UP_TO_DATE && snapshot.checkedAtMs > 0L -> UpdateTilePresentation(
                title = getString(R.string.menu_app_updates),
                subtitle = getString(R.string.tv_update_uptodate_subtitle, BuildConfig.VERSION_NAME),
                highlighted = false,
                iconTint = null,
            )
            else -> UpdateTilePresentation(
                title = getString(R.string.menu_app_updates),
                subtitle = getString(R.string.tv_update_auto_hint),
                highlighted = false,
                iconTint = null,
            )
        }
    }

    private data class UpdateTilePresentation(
        val title: String,
        val subtitle: String,
        val highlighted: Boolean,
        val iconTint: Int?,
    )

    private fun handleAppUpdateTile() {
        if (!isAdded || view == null) return
        val context = requireContext()
        val snapshot = io.nekohasekai.sagernet.ui.update.AutoAppUpdateManager.readSnapshot(context)
        val currentCode = BuildConfig.VERSION_CODE.toLong()
        if (snapshot.phase == io.nekohasekai.sagernet.ui.update.AutoUpdatePhase.READY && snapshot.hasNewerVersion(currentCode)) {
            val sizeText = android.text.format.Formatter.formatShortFileSize(context, snapshot.apkSize)
            val body = getString(
                R.string.tv_update_offer_body,
                BuildConfig.VERSION_NAME,
                currentCode,
                snapshot.version,
                snapshot.versionCode,
                snapshot.apkName,
                sizeText,
                snapshot.commit.take(8),
            )
            val current = show(
                AlertDialog.Builder(context)
                    .setTitle(getString(R.string.tv_update_offer_title, snapshot.version))
                    .setMessage(body)
                    .setPositiveButton(R.string.tv_update_install_now) { _, _ -> installAutoUpdateReady() }
                    .setNeutralButton(R.string.tv_update_open_screen) { _, _ -> openFullScreen(R.id.nav_app_updates) }
                    .setNegativeButton(R.string.tv_update_later, null),
            )
            current.getButton(AlertDialog.BUTTON_POSITIVE)?.apply {
                isFocusableInTouchMode = true
                requestFocus()
            }
            return
        }
        val channelLabel = getString(
            if (snapshot.channel == io.nekohasekai.sagernet.ui.update.UpdateChannel.TEST) {
                R.string.update_channel_test
            } else {
                R.string.update_channel_stable
            },
        )
        val statusLine = buildUpdateTilePresentation(snapshot).subtitle
        val message = buildString {
            append(
                getString(
                    R.string.tv_update_status_dialog_body,
                    BuildConfig.VERSION_NAME,
                    currentCode,
                    channelLabel,
                    statusLine,
                ),
            )
            if (snapshot.lastError.isNotBlank()) {
                append("\n\n").append(snapshot.lastError)
            }
        }
        val current = show(
            AlertDialog.Builder(context)
                .setTitle(R.string.menu_app_updates)
                .setMessage(message)
                .setPositiveButton(R.string.tv_update_check_now) { _, _ ->
                    toast(R.string.tv_update_check_started)
                    io.nekohasekai.sagernet.ui.update.AutoAppUpdateManager.triggerImmediateCheck(context)
                }
                .setNeutralButton(R.string.tv_update_open_screen) { _, _ -> openFullScreen(R.id.nav_app_updates) }
                .setNegativeButton(android.R.string.cancel, null),
        )
        current.getButton(AlertDialog.BUTTON_POSITIVE)?.apply {
            isFocusableInTouchMode = true
            requestFocus()
        }
    }

    private fun installAutoUpdateReady() {
        val context = requireContext()
        val snapshot = io.nekohasekai.sagernet.ui.update.AutoAppUpdateManager.readSnapshot(context)
        val build = snapshot.toUpdateBuild() ?: run { openFullScreen(R.id.nav_app_updates); return }
        val file = java.io.File(snapshot.readyFilePath)
        launchWork {
            val appContext = context.applicationContext
            val updater = io.nekohasekai.sagernet.ui.update.GitHubUpdater(appContext)
            withContext(Dispatchers.IO) { updater.verifyReady(file, build) }
            if (!isAdded || !isResumed) return@launchWork
            pendingAutoUpdateInstall = !updater.canInstall()
            withContext(Dispatchers.IO) { io.nekohasekai.sagernet.ui.update.UpdateReceipt.expect(appContext, build.versionCode) }
            try {
                updater.install(requireActivity(), file)
            } catch (error: Exception) {
                io.nekohasekai.sagernet.ui.update.UpdateReceipt.clearExpected(appContext)
                throw error
            }
            toast(if (pendingAutoUpdateInstall) R.string.update_install_permission else R.string.update_install_launched)
        }
    }

    private fun openFullScreen(destination: Int) {
        startActivity(Intent(requireContext(), MainActivity::class.java).putExtra("tv_tools", true).putExtra("tv_destination", destination))
    }
    private fun showAllFunctions() {
        // Reuse upstream screens, including their complete menus. Do not maintain a lossy copy.
        val entries = TvFunctionCatalog.entries(requireContext(), DataStore.enableClashAPI, io.nekohasekai.sagernet.ktx.isPlay)
        val labels = entries.map { it.title } + getString(R.string.app_language)
        show(AlertDialog.Builder(requireContext()).setTitle(R.string.tv_all_functions)
            .setItems(labels.toTypedArray()) { _, index ->
                if (index < entries.size) {
                    openFullScreen(entries[index].id)
                } else {
                    showLanguagePicker()
                }
            }
            .setNegativeButton(android.R.string.cancel, null))
    }
    private fun showLanguagePicker() {
        val ctx = requireContext()
        val tags = resources.getStringArray(R.array.app_language_value)
        val names = resources.getStringArray(R.array.app_language_entry)
        val current = io.nekohasekai.sagernet.utils.AppLanguage.currentEffectiveTag(ctx)
        val checked = tags.indexOfFirst { it == current }.let { if (it >= 0) it else 0 }
        show(
            AlertDialog.Builder(ctx)
                .setTitle(R.string.app_language)
                .setSingleChoiceItems(names, checked) { dialog, which ->
                    dialog.dismiss()
                    val chosenTag = tags.getOrNull(which).orEmpty()
                    io.nekohasekai.sagernet.utils.AppLanguage.applyLanguageSelection(ctx, chosenTag)
                    activity?.recreate()
                }
                .setNegativeButton(android.R.string.cancel, null),
        )
    }
    private fun showGroupAutoCheckSettings(group: ProxyGroup) {
        val ctx = requireContext()
        val intervals = ProfileQualityMonitorPolicy.SUPPORTED_INTERVALS_MINUTES
        val currentMin = ProfileQualityBackgroundManager.intervalMinutes(ctx)
        val speedEnabled = ProfileQualityBackgroundManager.measureSpeedEnabled(ctx)
        val byeAutoEnabled = io.nekohasekai.sagernet.byedpi.ByeDpiProfileStore.isAutoTuneInBackgroundEnabled()

        val items = mutableListOf<Pair<String, () -> Unit>>()
        if (group.type == GroupType.SUBSCRIPTION) {
            val sub = group.subscription
            val subAuto = sub?.autoUpdate == true
            val delayHours = ((sub?.autoUpdateDelay ?: 1440).coerceAtLeast(60)) / 60
            items += getString(
                if (subAuto) R.string.tv_group_sub_auto_update_on else R.string.tv_group_sub_auto_update_off,
                delayHours,
            ) to {
                launchWork {
                    withContext(Dispatchers.IO) {
                        val liveGroup = SagerDatabase.groupDao.getById(group.id) ?: return@withContext
                        val bean = liveGroup.subscription ?: io.nekohasekai.sagernet.database.SubscriptionBean()
                        bean.autoUpdate = !subAuto
                        if ((bean.autoUpdateDelay ?: 0) < 15) bean.autoUpdateDelay = 1440
                        liveGroup.subscription = bean
                        io.nekohasekai.sagernet.database.GroupManager.updateGroup(liveGroup)
                    }
                    requestSnapshot()
                }
            }
        }
        items += getString(R.string.tv_quality_check_all_now) to {
            toast(R.string.tv_quality_bg_started)
            ProfileQualityBackgroundManager.triggerAllDueNow(ctx, force = true)
        }
        items += getString(R.string.byedpi_group_tune_action) to {
            toast(R.string.byedpi_group_tune_started)
            ProfileQualityBackgroundManager.startExplicitGroupByeDpiTune(ctx, group.id) { tuned, improved ->
                if (isAdded) {
                    toast(getString(R.string.byedpi_group_tune_done, tuned, improved))
                    requestSnapshot()
                }
            }
        }
        items += getString(R.string.byedpi_create_standalone) to {
            launchWork {
                io.nekohasekai.sagernet.byedpi.ByeDpiUiHelper.createOrGetStandaloneProfile(ctx, group.id)
                requestSnapshot()
            }
        }
        items += getString(if (speedEnabled) R.string.tv_quality_speed_on else R.string.tv_quality_speed_off) to {
            ProfileQualityBackgroundManager.setMeasureSpeedEnabled(ctx, !speedEnabled)
            showGroupAutoCheckSettings(group)
        }
        items += getString(if (byeAutoEnabled) R.string.byedpi_group_auto_bg_on else R.string.byedpi_group_auto_bg_off) to {
            io.nekohasekai.sagernet.byedpi.ByeDpiProfileStore.setAutoTuneInBackgroundEnabled(!byeAutoEnabled)
            showGroupAutoCheckSettings(group)
        }
        intervals.forEach { min ->
            val label = when (min) {
                0 -> getString(R.string.tv_quality_interval_off)
                15 -> getString(R.string.tv_quality_interval_15m)
                30 -> getString(R.string.tv_quality_interval_30m)
                60 -> getString(R.string.tv_quality_interval_1h)
                180 -> getString(R.string.tv_quality_interval_3h)
                360 -> getString(R.string.tv_quality_interval_6h)
                else -> getString(R.string.tv_quality_interval_24h)
            }
            val mark = if (min == currentMin) "✓ " else ""
            items += "$mark${getString(R.string.tv_quality_auto_interval, label)}" to {
                ProfileQualityBackgroundManager.setIntervalMinutes(ctx, min)
                requestSnapshot()
            }
        }
        items += getString(R.string.tv_test_clear) to {
            launchWork {
                if (DataStore.runningTest) { toast(R.string.tv_wait); return@launchWork }
                withContext(Dispatchers.IO) {
                    SagerDatabase.proxyDao.getByGroup(group.id).forEach {
                        it.status = 0; it.ping = 0; it.error = null
                        ProfileManager.updateProfile(it)
                    }
                }
                requestSnapshot()
            }
        }

        show(
            AlertDialog.Builder(ctx)
                .setTitle(R.string.tv_quality_auto_title)
                .setItems(items.map { it.first }.toTypedArray()) { _, which ->
                    items[which].second.invoke()
                }
                .setNegativeButton(android.R.string.cancel, null),
        )
    }

    private fun checkSingleProfile(entity: ProxyEntity) {
        if (DataStore.runningTest) { toast(R.string.tv_wait); return }
        toast(R.string.tv_quality_bg_started)
        launchWork {
            val ctx = requireContext()
            val tcp = if (phase != TvVpnPhase.CONNECTED && entity.requireBean().canTCPing()) {
                runCatching { TvDiagnostics.tcp(entity) }.getOrNull()
            } else null
            var rtt = -1
            var failure: io.nekohasekai.sagernet.group.SubscriptionFailureCategory? = null
            try {
                rtt = withContext(Dispatchers.IO) { TvDiagnostics.url(entity) }
                ProfileQualityStore.recordProbeResult(entity.id, available = true, latencyMs = rtt, tcpMs = tcp)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                failure = io.nekohasekai.sagernet.group.SubscriptionFailureCategory.fromThrowable(error)
                ProfileQualityStore.recordProbeResult(entity.id, available = false, latencyMs = -1, tcpMs = tcp, failureCategory = failure.name)
            }
            val speed = if (rtt >= 0 && ProfileQualityBackgroundManager.measureSpeedEnabled(ctx)) {
                io.nekohasekai.sagernet.bg.proto.SpeedTestInstance(entity).measure()?.also {
                    ProfileQualityStore.recordBandwidth(entity.id, it.bytesPerSecond, 0L, it.bytesTransferred, 0L)
                }
            } else null
            withContext(Dispatchers.IO) {
                val fresh = SagerDatabase.proxyDao.getById(entity.id)
                if (fresh != null) {
                    fresh.status = if (rtt >= 0) 1 else 2
                    fresh.ping = if (rtt >= 0) rtt else 0
                    fresh.error = failure?.code
                    ProfileManager.updateProfile(fresh)
                }
            }
            requestSnapshot()
            if (!isAdded || !isResumed || view == null) return@launchWork
            val pingText = if (rtt >= 0) "$rtt ms" else (failure?.let { TvHealthReason.short(ctx, it) } ?: getString(R.string.tv_test_unavailable))
            val speedText = if (speed != null) android.text.format.Formatter.formatFileSize(ctx, speed.bytesPerSecond) + "/s" else "—"
            val summary = getString(R.string.tv_profile_check_result, pingText, speedText) + "\n\n" +
                io.nekohasekai.sagernet.ui.diagnostics.DiagnosticFaultAttribution.format(
                    ctx,
                    io.nekohasekai.sagernet.ui.diagnostics.ConnectionDiagnostic.capture(
                        entity,
                        entity.id,
                        io.nekohasekai.sagernet.ui.diagnostics.DiagnosticStage.URL_TEST,
                        failure,
                        elapsed = rtt,
                    ),
                )
            show(AlertDialog.Builder(ctx).setTitle(entity.displayName()).setMessage(summary).setPositiveButton(android.R.string.ok, null))
        }
    }

    /** Non-blocking background quality + optional speed check. Temporary test cores never alter running VPN.
     * Single isolated worker prevents abandoned native calls from queueing duplicates.
     */
    private class GroupQualityFailure(val category: io.nekohasekai.sagernet.group.SubscriptionFailureCategory): Exception()
    private fun showGroupQualityFailure(category: io.nekohasekai.sagernet.group.SubscriptionFailureCategory) {
        if(!isAdded||view==null)return
        // Only canonical codes; never log provider names, endpoints or exception text.
        android.util.Log.i("TunXBoxGroupQuality","Group stopped: NET_${category.name}; ranking not saved")
        show(AlertDialog.Builder(requireContext()).setTitle(R.string.tv_quality_title)
            .setMessage(getString(if(category==io.nekohasekai.sagernet.group.SubscriptionFailureCategory.CHANGED)R.string.tv_quality_changed else R.string.tv_quality_incomplete)+"\nNET_${category.name}")
            .setPositiveButton(android.R.string.ok,null))
    }
    private fun runGroupQuality(groupId: Long) {
        if(DataStore.runningTest){toast(R.string.tv_wait);return}
        DataStore.runningTest=true
        val cancelled=java.util.concurrent.atomic.AtomicBoolean(false)
        explicitQualityProgress = ProfileQualityMonitorProgress(groupId, 0, 0)
        refreshCards()
        if (qualityWorkerOverride == null) toast(R.string.tv_quality_bg_started)
        testJob=viewLifecycleOwner.lifecycleScope.launch {
            val started=SystemClock.elapsedRealtime()
            var network: android.net.Network?=null
            val results=mutableListOf<TvQualityResult>()
            var ticker: Job?=null
            var step=""
            try {
                val operationJob=currentCoroutineContext()[Job]!!
                step="NETWORK_INITIALIZATION"
                network=withTimeoutOrNull(2000L) {
                    while(SagerNet.underlyingNetwork==null)delay(25)
                    SagerNet.underlyingNetwork
                }?:SagerNet.underlyingNetwork
                val original=withContext(Dispatchers.IO){SagerDatabase.groupDao.getById(groupId)}?:return@launch
                val targets=withContext(Dispatchers.IO){SagerDatabase.proxyDao.getByGroup(groupId)}
                if(targets.isEmpty()){toast(R.string.tv_empty);return@launch}
                explicitQualityProgress = ProfileQualityMonitorProgress(groupId, 0, targets.size)
                refreshCards()
                // These fingerprints stay in memory, never in reports or logs.
                fun fingerprint(profile: ProxyEntity)=java.security.MessageDigest.getInstance("SHA-256")
                    .digest(byteArrayOf(profile.type.toByte())+io.nekohasekai.sagernet.fmt.KryoConverters.serialize(profile.requireBean())).toList()
                val fingerprints=targets.associate {it.id to fingerprint(it)}
                ticker=launch {while(isActive){
                    explicitQualityProgress = ProfileQualityMonitorProgress(groupId, results.size, targets.size, stage = step)
                    refreshCards()
                    delay(500)
                }}
                val measureSpeed = qualityWorkerOverride == null && ProfileQualityBackgroundManager.measureSpeedEnabled(requireContext())
                withTimeout(TvGroupQuality.GROUP_LIMIT_MS) {
                    for(profile in targets) {
                        ensureActive()
                        if(SagerNet.underlyingNetwork==null) {
                            withTimeoutOrNull(2000L) {
                                while(SagerNet.underlyingNetwork==null)delay(50)
                            }
                        }
                        var quality: TvQualityResult?=null
                        val outcome=(qualityWorkerOverride ?: qualityWorker).check(profile.id,TvGroupQuality.PROFILE_LIMIT_MS) {
                            runBlocking {
                                var tcp: Int?=null
                                // Unprotected SocketFactory calls fail inside an active VPN; TestInstance bypasses VPN via protect_path.
                                if(phase!=TvVpnPhase.CONNECTED&&profile.requireBean().canTCPing()&&!cancelled.get()) {
                                    withContext(Dispatchers.Main){step=getString(R.string.tv_test_tcp)}
                                    tcp=try {qualityTcpProbe(profile)}catch(_: Exception){null}
                                }
                                val samples=mutableListOf<Int>()
                                var failure: io.nekohasekai.sagernet.group.SubscriptionFailureCategory?=null
                                repeat(TvGroupQuality.SAMPLES){index->
                                    if(cancelled.get())throw CancellationException()
                                    withContext(Dispatchers.Main){step=getString(R.string.tv_quality_sample,index+1,TvGroupQuality.SAMPLES)}
                                    try {
                                        val rtt = qualityUrlProbe(profile)
                                        samples.add(rtt)
                                        ProfileQualityStore.recordProbeResult(profile.id, available = true, latencyMs = rtt, tcpMs = tcp)
                                    } catch(error: Exception){
                                        if(error is CancellationException)throw error
                                        samples.add(-1)
                                        failure=io.nekohasekai.sagernet.group.SubscriptionFailureCategory.fromThrowable(error)
                                        ProfileQualityStore.recordProbeResult(profile.id, available = false, latencyMs = -1, tcpMs = tcp, failureCategory = failure?.name)
                                    }
                                }
                                val q=TvQualityResult(profile.id,samples,tcp,failure,System.currentTimeMillis())
                                if (q.successes > 0) {
                                    ProfileQualityStore.recordProbeResult(profile.id, available = true, latencyMs = q.medianMs, spreadMs = q.spreadMs, tcpMs = tcp)
                                }
                                quality=q
                                io.nekohasekai.sagernet.group.ConnectionTestResult(profile.id,System.currentTimeMillis(),0)
                            }
                        }
                        ensureActive()
                        // Per-profile timeouts or core errors record a failure instead of aborting the whole group.
                        val resolved = if (outcome.available && quality != null) quality!! else {
                            val failCat = outcome.category ?: io.nekohasekai.sagernet.group.SubscriptionFailureCategory.TIMEOUT
                            ProfileQualityStore.recordProbeResult(profile.id, available = false, latencyMs = -1, failureCategory = failCat.name)
                            TvQualityResult(profile.id, List(TvGroupQuality.SAMPLES) { -1 }, null, failCat, System.currentTimeMillis())
                        }
                        if (measureSpeed && resolved.successes > 0 && !cancelled.get()) {
                            val speed = io.nekohasekai.sagernet.bg.proto.SpeedTestInstance(profile).measure()
                            if (speed != null && speed.bytesPerSecond > 0L) {
                                ProfileQualityStore.recordBandwidth(profile.id, speed.bytesPerSecond, 0L, speed.bytesTransferred, 0L)
                            }
                        }
                        results.add(resolved)
                    }
                }
                ensureActive()
                val ranked=TvGroupQuality.ranked(results)
                val committed=withContext(Dispatchers.IO) {
                    var saved=false
                    SagerDatabase.instance.runInTransaction {
                        val current=SagerDatabase.groupDao.getById(groupId)
                        val fresh=SagerDatabase.proxyDao.getByGroup(groupId)
                        if(!operationJob.isActive||cancelled.get()||current!=original||
                            fresh.map {it.id}!=targets.map {it.id}||fresh.any {fingerprints[it.id]!=fingerprint(it)})return@runInTransaction
                        ranked.forEachIndexed {index,result->
                            val entity=fresh.first {it.id==result.id}
                            entity.userOrder=(index+1).toLong();entity.status=if(result.successes>0)1 else 2
                            entity.ping=if(result.successes>0)result.medianMs else 0
                            entity.error=if(result.successes==TvGroupQuality.SAMPLES)null else result.failure?.code
                            SagerDatabase.proxyDao.updateProxy(entity)
                        }
                        current!!.order=GroupOrder.BY_QUALITY;SagerDatabase.groupDao.updateGroup(current);saved=true
                    }
                    if(saved)GroupManager.postReload(groupId)
                    saved
                }
                if(!committed){showGroupQualityFailure(io.nekohasekai.sagernet.group.SubscriptionFailureCategory.CHANGED);return@launch}
                qualityByProfile=qualityByProfile.filterKeys {id->targets.none {it.id==id}}+results.associateBy {it.id}
                explicitQualityProgress = null
                requestSnapshot()
                val report=ranked.joinToString("\n\n") {r->
                    val name=targets.first {it.id==r.id}.displayName()
                    name+"\n"+getString(R.string.tv_quality_profile,r.successes,TvGroupQuality.SAMPLES)+
                        (if(r.successes>0)" · ${r.medianMs} ms" else " · "+TvHealthReason.short(requireContext(),r.failure?:io.nekohasekai.sagernet.group.SubscriptionFailureCategory.UNKNOWN))+"\n"+
                        getString(R.string.tv_quality_tcp,r.tcpMs?.let {"$it ms"}?:getString(R.string.tv_test_unavailable))+
                        (r.spreadMs?.let {" · "+getString(R.string.tv_quality_spread,it)}?:"")
                }
                if (isAdded && isResumed && view != null) {
                    show(AlertDialog.Builder(requireContext()).setTitle(R.string.tv_test_complete)
                        .setMessage(report+"\n\n"+getString(R.string.tv_quality_scope)).setPositiveButton(android.R.string.ok,null))
                }
            } catch(error: CancellationException){
                if(error is TimeoutCancellationException)showGroupQualityFailure(io.nekohasekai.sagernet.group.SubscriptionFailureCategory.TIMEOUT) else throw error
            } catch(error: Exception){showGroupQualityFailure(if(error is GroupQualityFailure)error.category else io.nekohasekai.sagernet.group.SubscriptionFailureCategory.fromThrowable(error))}
            finally {cancelled.set(true);ticker?.cancel();explicitQualityProgress=null;DataStore.runningTest=false;if(view!=null&&isAdded)refreshCards()}
        }
    }

}
