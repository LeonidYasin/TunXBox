package io.nekohasekai.sagernet.bg

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.*
import android.widget.Toast
import io.nekohasekai.sagernet.Action
import io.nekohasekai.sagernet.BootReceiver
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.aidl.ISagerNetService
import io.nekohasekai.sagernet.aidl.ISagerNetServiceCallback
import io.nekohasekai.sagernet.bg.proto.ProxyInstance
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.SagerDatabase
import io.nekohasekai.sagernet.ktx.*
import io.nekohasekai.sagernet.plugin.PluginManager
import io.nekohasekai.sagernet.utils.DefaultNetworkListener
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import libcore.Libcore
import moe.matsuri.nb4a.Protocols
import moe.matsuri.nb4a.utils.Util
import java.net.UnknownHostException

class BaseService {

    enum class State(
        val canStop: Boolean = false,
        val started: Boolean = false,
        val connected: Boolean = false,
    ) {
        /**
         * Idle state is only used by UI and will never be returned by BaseService.
         */
        Idle, Connecting(true, true, false), Connected(true, true, true), Stopping, Stopped,
    }

    interface ExpectedException

    class Data internal constructor(private val service: Interface) {
        var state = State.Stopped
        var proxy: ProxyInstance? = null
        var notification: ServiceNotification? = null

        val receiver = broadcastReceiver { ctx, intent ->
            when (intent.action) {
                Intent.ACTION_SHUTDOWN -> service.persistStats()
                Action.RELOAD -> service.reload()
                // Action.SWITCH_WAKE_LOCK -> runOnDefaultDispatcher { service.switchWakeLock() }
                PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED -> {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                        if (SagerNet.power.isDeviceIdleMode) {
                            proxy?.box?.sleep()
                        } else {
                            proxy?.box?.wake()
                            if (DataStore.wakeResetConnections) {
                                Libcore.resetAllConnections(true)
                            }
                        }
                    }
                }

                Action.RESET_UPSTREAM_CONNECTIONS -> runOnDefaultDispatcher {
                    Libcore.resetAllConnections(true)
                    runOnMainDispatcher {
                        Util.collapseStatusBar(ctx)
                        Toast.makeText(ctx, "Reset upstream connections done", Toast.LENGTH_SHORT)
                            .show()
                    }
                }

                else -> service.stopRunner()
            }
        }
        var closeReceiverRegistered = false

        val binder = Binder(this)
        var connectingJob: Job? = null
        var failoverMonitorJob: Job? = null
        var appTelemetryJob: Job? = null
        var failoverSwitches: Int = 0
        var failoverCooldownUntilMs: Long = 0L
        var failoverLastSwitchAtMs: Long = 0L
        val failoverTried = linkedSetOf<Long>()
        var failoverProfileId: Long = 0L
        var failoverExhaustedRecorded: Boolean = false
        var sessionConnectedAtElapsedMs: Long = 0L
        var sessionLastUptimeFlushElapsedMs: Long = 0L
        var wasPhysicalNetworkLost: Boolean = false
        var hadConnectionAlert: Boolean = false
        var overlayConnectedAfterFailover: Boolean = false
        val failoverTracker = io.nekohasekai.sagernet.ui.tv.TvFailoverHealthTracker()
        val stallDetector = io.nekohasekai.sagernet.ui.tv.TvYoutubeStallDetector()
        @Volatile var pendingTrafficStall: Boolean = false
        @Volatile var lastMeasuredRxRateBps: Long = 0L

        fun resetFailoverChain() {
            failoverSwitches = 0
            failoverCooldownUntilMs = 0L
            failoverLastSwitchAtMs = 0L
            failoverTried.clear()
            failoverProfileId = 0L
            failoverExhaustedRecorded = false
            hadConnectionAlert = false
            pendingTrafficStall = false
            lastMeasuredRxRateBps = 0L
            failoverTracker.reset()
            stallDetector.reset()
        }

        fun changeState(s: State, msg: String? = null) {
            if (state == s && msg == null) return
            state = s
            DataStore.serviceState = s
            io.nekohasekai.sagernet.ui.diagnostics.DiagnosticTimeline.recordAsync(
                stage = "VPN_STATE",
                code = s.name,
                profileId = (proxy?.profile?.id ?: DataStore.currentProfile).takeIf { it > 0L } ?: DataStore.selectedProxy,
                detail = msg.orEmpty(),
                process = "bg",
            )
            binder.stateChanged(s, msg)
        }
    }

    class Binder(private var data: Data? = null) : ISagerNetService.Stub(), CoroutineScope,
        AutoCloseable {
        private val callbacks = object : RemoteCallbackList<ISagerNetServiceCallback>() {
            override fun onCallbackDied(callback: ISagerNetServiceCallback?, cookie: Any?) {
                callback?.asBinder()?.let { callbackIdMap.remove(it) }
                super.onCallbackDied(callback, cookie)
                maybeStartDiagnosticMcpInBg(delayMs = 150L)
            }
        }

        val callbackIdMap = java.util.concurrent.ConcurrentHashMap<IBinder, Int>()

        override val coroutineContext = Dispatchers.Main.immediate + Job()

        private fun hasAliveUiConnection(): Boolean =
            io.nekohasekai.sagernet.ui.diagnostics.DiagnosticMcpHandoffPolicy.hasAliveUiConnection(callbackIdMap.values)

        internal fun maybeStartDiagnosticMcpInBg(delayMs: Long = 0L) {
            val d = data ?: return
            val serviceCtx = (d.proxy?.service as? Context) ?: (DataStore.baseService as? Context) ?: return
            runOnDefaultDispatcher {
                if (delayMs > 0L) delay(delayMs)
                val state = d.state
                val active = state == State.Connecting || state == State.Connected
                if (io.nekohasekai.sagernet.ui.diagnostics.DiagnosticMcpHandoffPolicy.shouldBgHostDiagnosticServer(
                        serverEnabled = io.nekohasekai.sagernet.ui.diagnostics.DiagnosticMcpPreferences.enabled,
                        serviceRunning = active,
                        hasAliveUiConnection = hasAliveUiConnection(),
                    )
                ) {
                    io.nekohasekai.sagernet.ui.diagnostics.DiagnosticMcpController.ensureInitialized(
                        serviceCtx,
                        bindRetryMs = io.nekohasekai.sagernet.ui.diagnostics.DiagnosticMcpHandoffPolicy.DEFAULT_HANDOFF_WAIT_MS,
                    )
                }
            }
        }

        override fun getState(): Int = (data?.state ?: State.Idle).ordinal
        override fun getProfileName(): String = data?.proxy?.displayProfileName ?: "Idle"

        override fun registerCallback(cb: ISagerNetServiceCallback, id: Int) {
            if (id == SagerConnection.CONNECTION_ID_RESTART_BG) {
                Runtime.getRuntime().exit(0)
                return
            }
            if (!callbackIdMap.containsKey(cb.asBinder())) {
                callbacks.register(cb)
            }
            callbackIdMap[cb.asBinder()] = id
        }

        private val broadcastMutex = Mutex()

        suspend fun broadcast(work: (ISagerNetServiceCallback) -> Unit) {
            broadcastMutex.withLock {
                val count = callbacks.beginBroadcast()
                try {
                    repeat(count) {
                        try {
                            work(callbacks.getBroadcastItem(it))
                        } catch (_: RemoteException) {
                        } catch (_: Exception) {
                        }
                    }
                } finally {
                    callbacks.finishBroadcast()
                }
            }
        }

        override fun unregisterCallback(cb: ISagerNetServiceCallback) {
            callbackIdMap.remove(cb.asBinder())
            callbacks.unregister(cb)
            maybeStartDiagnosticMcpInBg(delayMs = 150L)
        }

        private val reportBusy = java.util.concurrent.atomic.AtomicBoolean(false)
        internal fun runSerializedUrlProbe(
            profile: Long,
            capturedProxy: io.nekohasekai.sagernet.bg.proto.ProxyInstance?,
        ): io.nekohasekai.sagernet.group.ConnectionTestResult {
            val time = System.currentTimeMillis()
            fun record(result: io.nekohasekai.sagernet.group.ConnectionTestResult): io.nekohasekai.sagernet.group.ConnectionTestResult {
                if (data?.proxy === capturedProxy && ((data?.proxy?.profile?.id ?: DataStore.currentProfile) == profile)) {
                    io.nekohasekai.sagernet.ui.diagnostics.ConnectionDiagnosticJournal.url(capturedProxy?.profile, result)
                    connectionTestResult(result.encode())
                }
                return result
            }
            fun failed(category: io.nekohasekai.sagernet.group.SubscriptionFailureCategory, save: Boolean = true): io.nekohasekai.sagernet.group.ConnectionTestResult {
                val res = io.nekohasekai.sagernet.group.ConnectionTestResult(profile, time, -1, category)
                return if (save) record(res) else res
            }
            val box = capturedProxy?.box ?: return failed(io.nekohasekai.sagernet.group.SubscriptionFailureCategory.CORE)
            if (!reportBusy.compareAndSet(false, true)) {
                return failed(io.nekohasekai.sagernet.group.SubscriptionFailureCategory.BUSY, save = false)
            }
            return try {
                val elapsed = Libcore.urlTest(box, DataStore.connectionTestURL, 6000)
                if (elapsed < 0) failed(io.nekohasekai.sagernet.group.SubscriptionFailureCategory.UNKNOWN)
                else record(io.nekohasekai.sagernet.group.ConnectionTestResult(profile, time, elapsed))
            } catch (error: Exception) {
                failed(io.nekohasekai.sagernet.group.SubscriptionFailureCategory.fromThrowable(error))
            } finally {
                reportBusy.set(false)
            }
        }

        override fun testConnectionReport(): String {
            val capturedProxy = data?.proxy
            val profile = (capturedProxy?.profile?.id ?: DataStore.currentProfile).coerceAtLeast(0L)
            return runSerializedUrlProbe(profile, capturedProxy).encode()
        }
        override fun urlTest(): Int {
            if (data?.proxy?.box == null) {
                error("core not started")
            }
            try {
                return Libcore.urlTest(
                    data!!.proxy!!.box, DataStore.connectionTestURL, 3000
                )
            } catch (e: Exception) {
                error(Protocols.genFriendlyMsg(e.readableMessage))
            }
        }

        override fun getDiagnosticSnapshotJson(): String {
            val d = data
            val proxy = d?.proxy
            val runningId = proxy?.profile?.id ?: DataStore.currentProfile
            val coreJson = runCatching { Libcore.getRuntimeSnapshotJSON(proxy?.box) }.getOrDefault("{}")
            return org.json.JSONObject().apply {
                put("state", (d?.state ?: State.Idle).name)
                put("activeProfileId", runningId)
                put("storedCurrentProfileId", DataStore.currentProfile)
                put("selectedProfileId", DataStore.selectedProxy)
                put("profileName", profileName)
                put("serviceMode", DataStore.serviceMode)
                put("upstreamInterface", (d?.proxy?.service?.upstreamInterfaceName).orEmpty())
                put("underlyingNetworkPresent", SagerNet.underlyingNetwork != null)
                put("foregroundUiConnected", callbackIdMap.containsValue(SagerConnection.CONNECTION_ID_MAIN_ACTIVITY_FOREGROUND))
                put("core", runCatching { org.json.JSONObject(coreJson) }.getOrDefault(org.json.JSONObject()))
            }.toString()
        }

        override fun getRecentCoreLogsJson(maxLines: Int): String {
            val bounded = maxLines.coerceIn(1, 300)
            val raw = runCatching { Libcore.getRecentCoreLogsJSON(bounded) }.getOrDefault("[]")
            return runCatching {
                val arr = org.json.JSONArray(raw)
                val out = org.json.JSONArray()
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    out.put(
                        org.json.JSONObject()
                            .put("timeMs", obj.optLong("timeMs", 0L))
                            .put("level", obj.optInt("level", 0))
                            .put("message", io.nekohasekai.sagernet.ui.diagnostics.DiagnosticLogRedactor.redactLine(obj.optString("message", "")))
                    )
                }
                out.toString()
            }.getOrDefault("[]")
        }

        override fun resetUpstreamConnections() {
            runOnDefaultDispatcher {
                Libcore.resetAllConnections(true)
                io.nekohasekai.sagernet.ui.diagnostics.DiagnosticTimeline.record("RESET_CONNECTIONS", "OK", detail = "Manual or diagnostic connection reset", process = "bg")
            }
        }

        override fun resetFailoverChain() {
            data?.resetFailoverChain()
        }

        override fun handOffDiagnosticMcpToUi(): Int {
            val port = io.nekohasekai.sagernet.ui.diagnostics.DiagnosticMcpController.currentPort() ?: 0
            io.nekohasekai.sagernet.ui.diagnostics.DiagnosticMcpController.stopForProcessHandoff()
            return port
        }

        override fun stopDiagnosticMcp() {
            io.nekohasekai.sagernet.ui.diagnostics.DiagnosticMcpController.stopForProcessHandoff()
        }

        fun connectionTestResult(encodedResult: String) = launch {
            broadcast { it.cbConnectionTestResult(encodedResult) }
        }

        fun selectorUpdated(id: Long) = launch {
            broadcast { it.cbSelectorUpdate(id) }
        }

        fun stateChanged(s: State, msg: String?) = launch {
            val profileName = profileName
            broadcast { it.stateChanged(s.ordinal, profileName, msg) }
        }

        fun missingPlugin(pluginName: String) = launch {
            val profileName = profileName
            broadcast { it.missingPlugin(profileName, pluginName) }
        }

        override fun close() {
            callbacks.kill()
            cancel()
            data = null
        }
    }

    interface Interface {
        val data: Data
        val tag: String
        fun createNotification(profileName: String): ServiceNotification

        fun onBind(intent: Intent): IBinder? =
            if (intent.action == Action.SERVICE) data.binder else null

        fun reload() {
            if (DataStore.selectedProxy == 0L) {
                stopRunner(false, (this as Context).getString(R.string.profile_empty))
                return
            }
            if (canReloadSelector()) {
                val ent = SagerDatabase.proxyDao.getById(DataStore.selectedProxy)
                val tag = data.proxy!!.config.profileTagMap[ent?.id] ?: ""
                if (tag.isNotBlank() && ent != null) {
                    // select from GUI
                    data.proxy!!.box.selectOutbound(tag)
                    DataStore.currentProfile = ent.id
                    data.binder.stateChanged(data.state, ent.displayName())
                    // or select from webui
                    // => selector_OnProxySelected
                }
                return
            }
            val s = data.state
            when {
                s == State.Stopped -> startRunner()
                s.canStop -> stopRunner(true)
                else -> Logs.w("Illegal state $s when invoking use")
            }
        }

        fun canReloadSelector(): Boolean {
            if ((data.proxy?.config?.selectorGroupId ?: -1L) < 0) return false
            val ent = SagerDatabase.proxyDao.getById(DataStore.selectedProxy) ?: return false
            val tmpBox = ProxyInstance(ent)
            tmpBox.buildConfigTmp()
            if (tmpBox.lastSelectorGroupId == data.proxy?.lastSelectorGroupId) {
                return true
            }
            return false
        }

        suspend fun startProcesses() {
            data.proxy!!.launch()
        }

        fun startRunner() {
            this as Context
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(Intent(this, javaClass))
            else startService(Intent(this, javaClass))
        }

        fun killProcesses() {
            flushSessionUptime()
            collectAppTelemetryOnce()
            data.failoverMonitorJob?.cancel()
            data.failoverMonitorJob = null
            data.appTelemetryJob?.cancel()
            data.appTelemetryJob = null
            data.proxy?.close()
            wakeLock?.apply {
                release()
                wakeLock = null
            }
            runOnDefaultDispatcher {
                DefaultNetworkListener.stop(this)
            }
        }

        private fun flushSessionUptime() {
            val activeId = data.proxy?.profile?.id ?: DataStore.currentProfile
            val started = data.sessionConnectedAtElapsedMs
            val last = data.sessionLastUptimeFlushElapsedMs
            if (activeId > 0L && started > 0L && last > 0L) {
                val now = SystemClock.elapsedRealtime()
                val delta = now - last
                if (delta > 0L) {
                    data.sessionLastUptimeFlushElapsedMs = now
                    io.nekohasekai.sagernet.ui.tv.ProfileQualityStore.recordSessionUptime(
                        activeId,
                        delta,
                        now - started,
                    )
                }
            }
        }

        fun stopRunner(restart: Boolean = false, msg: String? = null) {
            if (!restart && !msg.isNullOrBlank()) {
                io.nekohasekai.sagernet.ui.tv.TvStatusOverlayManager.notifyCoreError(
                    this as Context,
                    data.proxy?.profile?.displayName(),
                    msg,
                )
            }
            DataStore.baseService = null
            DataStore.vpnService = null

            if (data.state == State.Stopping) return
            data.notification?.destroy()
            data.notification = null
            this as Service

            data.changeState(State.Stopping)

            runOnMainDispatcher {
                data.connectingJob?.cancelAndJoin() // ensure stop connecting first
                // we use a coroutineScope here to allow clean-up in parallel
                coroutineScope {
                    killProcesses()
                    val data = data
                    if (data.closeReceiverRegistered) {
                        unregisterReceiver(data.receiver)
                        data.closeReceiverRegistered = false
                    }
                    data.proxy = null
                }

                // change the state
                data.changeState(State.Stopped, msg)
                // stop the service if nothing has bound to it
                if (restart) startRunner() else {
                    io.nekohasekai.sagernet.ui.diagnostics.DiagnosticMcpController.stopForProcessHandoff()
                    stopSelf()
                }
            }
        }

        fun persistStats() {
            // TODO NEW save app stats?
        }

        // networks
        var upstreamInterfaceName: String?

        suspend fun preInit() {
            DefaultNetworkListener.start(this) { network ->
                if (network == null) {
                    SagerNet.underlyingNetwork = null
                    if (!data.wasPhysicalNetworkLost && data.state in setOf(State.Connecting, State.Connected)) {
                        data.wasPhysicalNetworkLost = true
                        data.hadConnectionAlert = true
                        io.nekohasekai.sagernet.ui.diagnostics.DiagnosticTimeline.record("NETWORK_CHANGE", "LOST", detail = "Physical network lost", process = "bg")
                        io.nekohasekai.sagernet.ui.tv.TvStatusOverlayManager.notifyNetworkLost(this@Interface as Context)
                    }
                    return@start
                }
                SagerNet.connectivity.getLinkProperties(network)?.also { link ->
                    SagerNet.underlyingNetwork = network
                    DataStore.vpnService?.updateUnderlyingNetwork()
                    val restored = data.wasPhysicalNetworkLost
                    data.wasPhysicalNetworkLost = false
                    val oldName = upstreamInterfaceName
                    if (oldName != link.interfaceName) {
                        upstreamInterfaceName = link.interfaceName
                    }
                    if (restored && data.state in setOf(State.Connecting, State.Connected)) {
                        io.nekohasekai.sagernet.ui.tv.TvStatusOverlayManager.notifyNetworkChanged(
                            this@Interface as Context,
                            link.interfaceName,
                            restoredFromLoss = true,
                        )
                    } else if (oldName != null && upstreamInterfaceName != null && oldName != upstreamInterfaceName) {
                        Logs.d("Network changed: $oldName -> $upstreamInterfaceName")
                        io.nekohasekai.sagernet.ui.diagnostics.DiagnosticTimeline.record("NETWORK_CHANGE", "CHANGED", detail = "$oldName -> $upstreamInterfaceName", process = "bg")
                        io.nekohasekai.sagernet.ui.tv.TvStatusOverlayManager.notifyNetworkChanged(
                            this@Interface as Context,
                            upstreamInterfaceName,
                            restoredFromLoss = false,
                        )
                        if (DataStore.networkChangeResetConnections) {
                            Libcore.resetAllConnections(true)
                        }
                    }
                }
            }
        }

        var wakeLock: PowerManager.WakeLock?
        fun acquireWakeLock()

        suspend fun lateInit() {
            wakeLock?.apply {
                release()
                wakeLock = null
            }

            if (DataStore.acquireWakeLock) {
                acquireWakeLock()
                data.notification?.postNotificationWakeLockStatus(true)
            } else {
                data.notification?.postNotificationWakeLockStatus(false)
            }
        }

        fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
            DataStore.baseService = this

            val data = data
            if (data.state != State.Stopped) return Service.START_NOT_STICKY
            val profile = SagerDatabase.proxyDao.getById(DataStore.selectedProxy)
            this as Context
            if (profile == null) { // gracefully shutdown: https://stackoverflow.com/q/47337857/2245107
                data.notification = createNotification("")
                stopRunner(false, getString(R.string.profile_empty))
                return Service.START_NOT_STICKY
            }

            data.failoverTracker.reset()
            if (data.failoverProfileId != 0L && data.failoverProfileId != profile.id) {
                data.resetFailoverChain()
            }
            io.nekohasekai.sagernet.ui.diagnostics.ConnectionDiagnosticJournal.clear()
            val proxy = ProxyInstance(profile, this)
            data.proxy = proxy
            BootReceiver.enabled = DataStore.persistAcrossReboot
            if (!data.closeReceiverRegistered) {
                val filter = IntentFilter().apply {
                    addAction(Action.RELOAD)
                    addAction(Intent.ACTION_SHUTDOWN)
                    addAction(Action.CLOSE)
                    // addAction(Action.SWITCH_WAKE_LOCK)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                        addAction(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED)
                    }
                    addAction(Action.RESET_UPSTREAM_CONNECTIONS)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    registerReceiver(
                        data.receiver,
                        filter,
                        "$packageName.SERVICE",
                        null,
                        Context.RECEIVER_EXPORTED
                    )
                } else {
                    registerReceiver(
                        data.receiver,
                        filter,
                        "$packageName.SERVICE",
                        null
                    )
                }
                data.closeReceiverRegistered = true
            }

            data.changeState(State.Connecting)
            data.binder.maybeStartDiagnosticMcpInBg(delayMs = 500L)
            io.nekohasekai.sagernet.ui.diagnostics.DiagnosticTimeline.record("STARTUP", "CONNECTING", profile.id, "type=${profile.displayType()}", process = "bg")
            data.connectingJob = runOnMainDispatcher {
                try {
                    data.notification = createNotification(ServiceNotification.genTitle(profile))

                    Executable.killAll()    // clean up old processes
                    preInit()
                    io.nekohasekai.sagernet.ui.diagnostics.DiagnosticTimeline.record("PRE_INIT", "OK", profile.id, "network=${SagerNet.underlyingNetwork != null}", process = "bg")
                    proxy.init()
                    DataStore.currentProfile = profile.id

                    proxy.processes = GuardedProcessPool {
                        io.nekohasekai.sagernet.ui.diagnostics.ConnectionDiagnosticJournal.startup(profile,
                            io.nekohasekai.sagernet.group.SubscriptionFailureCategory.fromThrowable(it),
                            io.nekohasekai.sagernet.ui.diagnostics.DiagnosticStage.RUNTIME)
                        io.nekohasekai.sagernet.ui.diagnostics.DiagnosticTimeline.record("RUNTIME", "NET_CORE", profile.id, it.readableMessage, process = "bg")
                        io.nekohasekai.sagernet.ui.tv.ProfileQualityStore.recordDrop(profile.id)
                        Logs.w(it)
                        val switched = tryCrashFailover(profile.id)
                        stopRunner(switched, if (switched) null else it.readableMessage)
                    }

                    data.failoverTracker.reset()
                    data.stallDetector.reset()
                    data.hadConnectionAlert = false
                    data.wasPhysicalNetworkLost = false
                    io.nekohasekai.sagernet.ui.tv.TvStatusOverlayManager.resetSessionGate()
                    startProcesses()
                    data.changeState(State.Connected)
                    val connectedElapsed = SystemClock.elapsedRealtime()
                    data.sessionConnectedAtElapsedMs = connectedElapsed
                    data.sessionLastUptimeFlushElapsedMs = connectedElapsed
                    val afterFailover = data.overlayConnectedAfterFailover
                    data.overlayConnectedAfterFailover = false
                    io.nekohasekai.sagernet.ui.tv.TvStatusOverlayManager.notifyConnected(
                        this@Interface as Context,
                        profile.displayName().orEmpty(),
                        io.nekohasekai.sagernet.byedpi.ByeDpiProfileStore.formatStatusLabel(profile.id, profile),
                        afterFailover = afterFailover,
                    )
                    io.nekohasekai.sagernet.ui.tv.ProfileQualityStore.recordSessionStart(profile.id)
                    io.nekohasekai.sagernet.ui.diagnostics.DiagnosticTimeline.record("CONNECTED", "OK", profile.id, "interface=${upstreamInterfaceName ?: "unknown"}", process = "bg")
                    startBackgroundFailoverMonitor()
                    startAppTelemetryMonitor()

                    lateInit()
                } catch (_: CancellationException) { // if the job was cancelled, it is canceller's responsibility to call stopRunner
                } catch (_: UnknownHostException) {
                    io.nekohasekai.sagernet.ui.diagnostics.ConnectionDiagnosticJournal.startup(profile,io.nekohasekai.sagernet.group.SubscriptionFailureCategory.DNS)
                    io.nekohasekai.sagernet.ui.diagnostics.DiagnosticTimeline.record("STARTUP", "NET_DNS", profile.id, "UnknownHostException", process = "bg")
                    io.nekohasekai.sagernet.ui.tv.ProfileQualityStore.recordDrop(profile.id)
                    if (tryStartupFailover(profile.id)) {
                        stopRunner(true, null)
                    } else {
                        stopRunner(false, getString(R.string.invalid_server))
                    }
                } catch (e: PluginManager.PluginNotFoundException) {
                    io.nekohasekai.sagernet.ui.diagnostics.ConnectionDiagnosticJournal.startup(profile,io.nekohasekai.sagernet.group.SubscriptionFailureCategory.CORE,
                        io.nekohasekai.sagernet.ui.diagnostics.DiagnosticStage.DEPENDENCY)
                    io.nekohasekai.sagernet.ui.diagnostics.DiagnosticTimeline.record("DEPENDENCY", "NET_CORE", profile.id, "missing plugin: ${e.plugin}", process = "bg")
                    Toast.makeText(this@Interface, e.readableMessage, Toast.LENGTH_SHORT).show()
                    Logs.w(e)
                    data.binder.missingPlugin(e.plugin)
                    stopRunner(false, null)
                } catch (exc: Throwable) {
                    val cat = io.nekohasekai.sagernet.group.SubscriptionFailureCategory.fromThrowable(exc)
                    io.nekohasekai.sagernet.ui.diagnostics.ConnectionDiagnosticJournal.startup(profile, cat)
                    io.nekohasekai.sagernet.ui.diagnostics.DiagnosticTimeline.record("STARTUP", "NET_${cat.name}", profile.id, exc.readableMessage, process = "bg")
                    io.nekohasekai.sagernet.ui.tv.ProfileQualityStore.recordDrop(profile.id)
                    if (exc.javaClass.name.endsWith("proxyerror")) {
                        // error from golang
                        Logs.w(exc.readableMessage)
                    } else {
                        Logs.w(exc)
                    }
                    if (tryStartupFailover(profile.id)) {
                        stopRunner(true, null)
                    } else {
                        stopRunner(
                            false, "${getString(R.string.service_failed)}: ${exc.readableMessage}"
                        )
                    }
                } finally {
                    data.connectingJob = null
                }
            }
            return Service.START_NOT_STICKY
        }

        private suspend fun selectFailoverTarget(
            failedId: Long,
            minimumDelayMs: Long,
            stage: String,
        ): Long? {
            if (!io.nekohasekai.sagernet.ui.tv.TvAutoFailoverPreferences.enabled) return null
            val order = io.nekohasekai.sagernet.ui.tv.TvAutoFailoverPreferences.fallbackOrder
            if (order.isEmpty()) return null
            data.failoverTried += failedId
            io.nekohasekai.sagernet.ui.tv.ProfileQualityBackgroundManager.scheduleSelfRepairForFailedProfile(
                this as Context,
                failedId,
            )
            val choice = io.nekohasekai.sagernet.ui.tv.TvAutoFailoverCoordinator.selectBestTarget(failedId, data.failoverTried)
            if (choice == null) {
                if (!data.failoverExhaustedRecorded) {
                    data.failoverExhaustedRecorded = true
                    io.nekohasekai.sagernet.ui.diagnostics.DiagnosticTimeline.record("FAILOVER_BG", "EXHAUSTED", failedId, "All fallback profiles failed", process = "bg")
                    val lastName = runCatching { SagerDatabase.proxyDao.getById(failedId)?.displayName() }.getOrNull()
                    io.nekohasekai.sagernet.ui.tv.TvStatusOverlayManager.notifyFailoverExhausted(this as Context, lastName)
                }
                return null
            }
            val now = SystemClock.elapsedRealtime()
            val waitMs = maxOf(data.failoverCooldownUntilMs - now, minimumDelayMs)
            if (waitMs > 0) delay(waitMs)
            val liveOrder = io.nekohasekai.sagernet.ui.tv.TvAutoFailoverPreferences.fallbackOrder
            if (!io.nekohasekai.sagernet.ui.tv.TvAutoFailoverPolicy.isCandidateStillAllowed(
                    io.nekohasekai.sagernet.ui.tv.TvAutoFailoverPreferences.enabled,
                    liveOrder,
                    choice
                )
            ) return null
            val switchAt = SystemClock.elapsedRealtime()
            val freshState = io.nekohasekai.sagernet.ui.tv.TvFailoverState(
                enabled = true,
                fallbackOrder = liveOrder,
                cooldownUntilMs = data.failoverCooldownUntilMs,
                lastSwitchAtMs = data.failoverLastSwitchAtMs,
                switchesThisSession = data.failoverSwitches,
                maxSwitchesPerSession = liveOrder.size,
                triedIds = data.failoverTried.toList()
            )
            if (io.nekohasekai.sagernet.ui.tv.TvAutoFailoverPolicy.decide(false, freshState, choice, switchAt).action != io.nekohasekai.sagernet.ui.tv.TvFailoverAction.SWITCH_TO) {
                return null
            }
            val next = io.nekohasekai.sagernet.ui.tv.TvAutoFailoverPolicy.applySwitch(
                freshState,
                choice,
                switchAt,
                cooldownMs = io.nekohasekai.sagernet.ui.tv.TvAutoFailoverPolicy.DEFAULT_MONITOR_COOLDOWN_MS
            )
            data.failoverSwitches = next.switchesThisSession
            data.failoverCooldownUntilMs = next.cooldownUntilMs
            data.failoverTried += choice
            data.failoverLastSwitchAtMs = switchAt
            data.failoverProfileId = choice
            data.failoverExhaustedRecorded = false
            data.failoverTracker.reset()
            DataStore.selectedProxy = choice
            data.binder.selectorUpdated(choice)
            data.overlayConnectedAfterFailover = true
            val fromName = runCatching { SagerDatabase.proxyDao.getById(failedId)?.displayName() }.getOrNull()
            val toName = runCatching { SagerDatabase.proxyDao.getById(choice)?.displayName() }.getOrNull()
            val targetDisplay = toName ?: ""
            val reasonText = when (stage) {
                "STARTUP_SWITCH" -> io.nekohasekai.sagernet.utils.AppLanguage.string(
                    this as Context,
                    R.string.failover_reason_startup,
                    targetDisplay,
                ) { "Startup failed — trying $targetDisplay" }
                "CRASH_SWITCH" -> io.nekohasekai.sagernet.utils.AppLanguage.string(
                    this as Context,
                    R.string.failover_reason_crash,
                    targetDisplay,
                ) { "Core/ByeDPI failure — switching to $targetDisplay" }
                "QUALITY_OPTIMIZE" -> io.nekohasekai.sagernet.utils.AppLanguage.string(
                    this as Context,
                    R.string.failover_reason_quality,
                    targetDisplay,
                ) { "Low quality or stall — switching to better profile: $targetDisplay" }
                else -> io.nekohasekai.sagernet.utils.AppLanguage.string(
                    this as Context,
                    R.string.failover_reason_timeout,
                    targetDisplay,
                ) { "Connection unresponsive for 10 s — switching to $targetDisplay" }
            }
            io.nekohasekai.sagernet.ui.tv.TvStatusOverlayManager.notifyFailoverSwitching(
                this as Context,
                fromName,
                toName,
                reasonText,
            )
            io.nekohasekai.sagernet.ui.diagnostics.DiagnosticTimeline.record("FAILOVER_BG", stage, choice, "from=$failedId to=$choice", process = "bg")
            return choice
        }

        private suspend fun tryStartupFailover(failedProfileId: Long): Boolean {
            if (data.state != State.Connecting) return false
            return selectFailoverTarget(
                failedProfileId,
                minimumDelayMs = 3_000L,
                stage = "STARTUP_SWITCH"
            ) != null
        }

        private suspend fun tryCrashFailover(failedProfileId: Long): Boolean {
            if (data.state !in setOf(State.Connecting, State.Connected)) return false
            return selectFailoverTarget(
                failedProfileId,
                minimumDelayMs = 3_000L,
                stage = "CRASH_SWITCH"
            ) != null
        }

        /**
         * Unified 10-second health monitor for Auto-Failover in both foreground UI and background.
         * Confirms failure across two consecutive real proxy probes separated by >= 10 seconds
         * before switching to the next fallback profile.
         */
        private fun startBackgroundFailoverMonitor() {
            data.failoverMonitorJob?.cancel()
            data.failoverMonitorJob = runOnDefaultDispatcher {
                delay(io.nekohasekai.sagernet.ui.tv.TvAutoFailoverPolicy.INITIAL_CHECK_DELAY_MS)
                var checkedProfileOnce = 0L
                var healthyTicks = 0
                while (isActive && data.state == State.Connected) {
                    val failoverEnabled = io.nekohasekai.sagernet.ui.tv.TvAutoFailoverPreferences.enabled
                    if (!failoverEnabled) {
                        data.resetFailoverChain()
                    }
                    val overlayActive = io.nekohasekai.sagernet.ui.tv.TvOverlayPreferences.isEnabled()
                    val uiForeground = data.binder.callbackIdMap.containsValue(SagerConnection.CONNECTION_ID_MAIN_ACTIVITY_FOREGROUND)
                    val capturedProxy = data.proxy
                    val activeId = capturedProxy?.profile?.id ?: DataStore.currentProfile
                    if (activeId > 0L && capturedProxy != null && (failoverEnabled || overlayActive || uiForeground || checkedProfileOnce != activeId)) {
                        checkedProfileOnce = activeId
                        val result = io.nekohasekai.sagernet.group.BoundedConnectionCheck.shared.check(activeId) {
                            data.binder.runSerializedUrlProbe(activeId, capturedProxy)
                        }
                        if (data.state == State.Connected && data.proxy === capturedProxy) {
                            if (result.category != io.nekohasekai.sagernet.group.SubscriptionFailureCategory.BUSY &&
                                result.category != io.nekohasekai.sagernet.group.SubscriptionFailureCategory.CHANGED
                            ) {
                                io.nekohasekai.sagernet.ui.tv.ProfileQualityStore.recordProbeResult(
                                    profileId = activeId,
                                    available = result.available,
                                    latencyMs = result.elapsedMs,
                                    failureCategory = result.category?.name,
                                )
                            }
                            var optimizeSwitchTriggered = false
                            if (result.available) {
                                flushSessionUptime()
                                healthyTicks++
                                if (failoverEnabled && io.nekohasekai.sagernet.ui.tv.TvAutoFailoverPreferences.smartRankingEnabled && healthyTicks % 6 == 0) {
                                    io.nekohasekai.sagernet.ui.tv.TvAutoFailoverCoordinator.reRankCheckedProfiles()
                                }
                                if (data.hadConnectionAlert) {
                                    data.hadConnectionAlert = false
                                    io.nekohasekai.sagernet.ui.tv.TvStatusOverlayManager.notifyRecovered(
                                        this@Interface as Context,
                                        capturedProxy.displayProfileName,
                                        result.elapsedMs,
                                    )
                                }
                                val highLatency = data.stallDetector.onUrlProbe(true, result.elapsedMs)
                                val trafficStall = data.pendingTrafficStall
                                data.pendingTrafficStall = false
                                if (highLatency) {
                                    io.nekohasekai.sagernet.ui.tv.TvStatusOverlayManager.notifyHighLatency(
                                        this@Interface as Context,
                                        capturedProxy.displayProfileName,
                                        result.elapsedMs,
                                    )
                                }
                                if ((highLatency || trafficStall) &&
                                    failoverEnabled &&
                                    io.nekohasekai.sagernet.ui.tv.TvAutoFailoverPreferences.smartRankingEnabled
                                ) {
                                    val upgradeId = io.nekohasekai.sagernet.ui.tv.TvAutoFailoverCoordinator.findUpgradeCandidateOnDegradation(
                                        activeId = activeId,
                                        activeLatencyMs = if (trafficStall) maxOf(result.elapsedMs, io.nekohasekai.sagernet.ui.tv.TvYoutubeStallDetector.DEFAULT_HIGH_LATENCY_MS) else result.elapsedMs,
                                        triedIds = data.failoverTried,
                                    )
                                    val chosenUpgrade = if (upgradeId != null && data.state == State.Connected && data.proxy === capturedProxy) {
                                        selectFailoverTarget(activeId, minimumDelayMs = 0L, stage = "QUALITY_OPTIMIZE")
                                    } else {
                                        null
                                    }
                                    if (io.nekohasekai.sagernet.ui.tv.TvAutoFailoverPolicy.shouldReloadAfterSwitch(
                                            isConnected = data.state == State.Connected,
                                            sameRunningProxy = data.proxy === capturedProxy,
                                            chosenId = chosenUpgrade,
                                            currentRunningId = activeId,
                                        )
                                    ) {
                                        optimizeSwitchTriggered = true
                                        runOnMainDispatcher { reload() }
                                    }
                                }
                            } else {
                                data.pendingTrafficStall = false
                                data.stallDetector.onUrlProbe(false, -1)
                            }
                            if (optimizeSwitchTriggered) {
                                delay(io.nekohasekai.sagernet.ui.tv.TvAutoFailoverPolicy.DEFAULT_CHECK_INTERVAL_MS)
                                continue
                            }
                            val now = SystemClock.elapsedRealtime()
                            val eval = data.failoverTracker.onResult(
                                result.available,
                                result.category,
                                now,
                                data.failoverLastSwitchAtMs,
                                activeRxBps = data.lastMeasuredRxRateBps,
                            )
                            if (eval.resetStableChain) {
                                if (data.failoverSwitches > 0 || data.failoverTried.isNotEmpty()) {
                                    io.nekohasekai.sagernet.ui.diagnostics.DiagnosticTimeline.record("FAILOVER_BG", "STABLE_RESET", activeId, "Healthy >= 60s", process = "bg")
                                }
                                data.resetFailoverChain()
                            } else if (!result.available) {
                                if (result.category != io.nekohasekai.sagernet.group.SubscriptionFailureCategory.BUSY &&
                                    result.category != io.nekohasekai.sagernet.group.SubscriptionFailureCategory.CHANGED
                                ) {
                                    data.hadConnectionAlert = true
                                }
                                if (!eval.confirmedFailure || !failoverEnabled) {
                                    if (data.failoverTracker.consecutiveFailures == 1 &&
                                        result.category != io.nekohasekai.sagernet.group.SubscriptionFailureCategory.BUSY &&
                                        result.category != io.nekohasekai.sagernet.group.SubscriptionFailureCategory.CHANGED
                                    ) {
                                        io.nekohasekai.sagernet.ui.tv.TvStatusOverlayManager.notifyFirstProbeFailure(
                                            this@Interface as Context,
                                            capturedProxy.displayProfileName,
                                            result.category,
                                            autoFailoverEnabled = failoverEnabled,
                                        )
                                        if (failoverEnabled) {
                                            io.nekohasekai.sagernet.ui.diagnostics.DiagnosticTimeline.record(
                                                "FAILOVER_BG",
                                                "FIRST_FAIL",
                                                activeId,
                                                "cat=${result.category}; rechecking in 10s",
                                                process = "bg"
                                            )
                                        }
                                    }
                                } else {
                                    io.nekohasekai.sagernet.ui.tv.ProfileQualityStore.recordDrop(activeId)
                                    val chosenFallback = if (data.state == State.Connected && data.proxy === capturedProxy) {
                                        selectFailoverTarget(activeId, minimumDelayMs = 0L, stage = "SWITCH")
                                    } else {
                                        null
                                    }
                                    if (io.nekohasekai.sagernet.ui.tv.TvAutoFailoverPolicy.shouldReloadAfterSwitch(
                                            isConnected = data.state == State.Connected,
                                            sameRunningProxy = data.proxy === capturedProxy,
                                            chosenId = chosenFallback,
                                            currentRunningId = activeId,
                                        )
                                    ) {
                                        runOnMainDispatcher { reload() }
                                    }
                                }
                            }
                        }
                    }
                    delay(io.nekohasekai.sagernet.ui.tv.TvAutoFailoverPolicy.DEFAULT_CHECK_INTERVAL_MS)
                }
            }
        }

        private fun collectAppTelemetryOnce() {
            if (!DataStore.appMonitorEnabled) return
            val box = data.proxy?.box ?: return
            val sessionMarker = data.sessionConnectedAtElapsedMs
            if (sessionMarker <= 0L) return
            val raw = runCatching { Libcore.getRuntimeSnapshotJSON(box) }.getOrNull().orEmpty()
            if (raw.isBlank()) return
            val newlyPromoted = runCatching {
                AppTelemetryJournal.ingestCoreSnapshot(
                    coreJsonRaw = raw,
                    sessionMarker = sessionMarker,
                    context = this as Context,
                )
            }.getOrDefault(emptyList())
            if (newlyPromoted.isNotEmpty()) {
                io.nekohasekai.sagernet.ui.diagnostics.DiagnosticTimeline.record(
                    "RU_TELEMETRY",
                    "AUTO_EXCLUDE",
                    detail = newlyPromoted.joinToString(","),
                    process = "bg",
                )
                if (data.state == State.Connected && DataStore.serviceMode == io.nekohasekai.sagernet.Key.MODE_VPN) {
                    runOnMainDispatcher { reload() }
                }
            }
        }

        private fun startAppTelemetryMonitor() {
            data.appTelemetryJob?.cancel()
            data.appTelemetryJob = runOnDefaultDispatcher {
                while (isActive && data.state == State.Connected) {
                    delay(2_000L)
                    if (data.state == State.Connected) {
                        collectAppTelemetryOnce()
                    }
                }
            }
        }
    }

}