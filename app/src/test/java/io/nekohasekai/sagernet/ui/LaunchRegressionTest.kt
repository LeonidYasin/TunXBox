package io.nekohasekai.sagernet.ui

import android.app.Application
import android.content.Intent
import android.os.Looper
import kotlinx.coroutines.launch
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.fmt.v2ray.parseDuckSoft
import io.nekohasekai.sagernet.ktx.isPreview
import okhttp3.HttpUrl.Companion.toHttpUrl
import io.nekohasekai.sagernet.ui.tv.MainBrowseFragment
import io.nekohasekai.sagernet.ui.tv.TvUiPreferences
import org.junit.Assert.*
import org.junit.Test
import org.junit.Before
import org.junit.After
import android.content.ComponentName
import io.nekohasekai.sagernet.Action
import io.nekohasekai.sagernet.bg.VpnService
import io.nekohasekai.sagernet.bg.BaseService
import androidx.room.MultiInstanceInvalidationService
import org.robolectric.RuntimeEnvironment
import org.robolectric.android.controller.ServiceController
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implements
import org.robolectric.annotation.Implementation

/** Exercise real Activity + Browse lifecycle, not just detached presenters.
 * Only native Go core initialization is omitted: JVM tests cannot load Android JNI.
 */
@Implements(value = SagerNet::class, isInAndroidSdk = false)
class StartupApplicationShadow : org.robolectric.shadows.ShadowApplication() {
    @Implementation fun onCreate() { /* Android JNI core is tested by APK/device acceptance. */ }
}

@Implements(value = com.jakewharton.processphoenix.ProcessPhoenix::class, isInAndroidSdk = false)
class PhoenixUiShadow {
    companion object {
        var restarted: Intent? = null
        @JvmStatic @Implementation
        fun triggerRebirth(context: android.content.Context, intents: Array<Intent>) { restarted = intents.firstOrNull() }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(application = SagerNet::class, shadows = [StartupApplicationShadow::class, PhoenixUiShadow::class], sdk = [28], qualifiers = "land")
class LaunchRegressionTest {
    private lateinit var room: ServiceController<MultiInstanceInvalidationService>
    private lateinit var vpn: ServiceController<VpnService>
    @Before fun realServiceBinders() {
        val app = RuntimeEnvironment.getApplication()
        val shadow = shadowOf(app)
        room = Robolectric.buildService(MultiInstanceInvalidationService::class.java).create()
        val roomIntent = Intent(app, MultiInstanceInvalidationService::class.java)
        shadow.setComponentNameAndServiceForBindService(ComponentName(app, MultiInstanceInvalidationService::class.java), room.get().onBind(roomIntent))
        vpn = Robolectric.buildService(VpnService::class.java).create()
        val vpnIntent = Intent(app, VpnService::class.java).setAction(Action.SERVICE)
        shadow.setComponentNameAndServiceForBindServiceForIntent(vpnIntent, ComponentName(app, VpnService::class.java), vpn.get().onBind(vpnIntent))
        shadow.setUnbindServiceCallsOnServiceDisconnected(false)
    }
    @After fun closeServices() { if (::vpn.isInitialized) vpn.destroy(); if (::room.isInitialized) room.destroy() }

    @Test fun trafficCallbackIdentityUsesBinderNotAidlWrapper() {
        val handle=object: android.os.Binder() {override fun queryLocalInterface(descriptor: String): android.os.IInterface?=null}
        val first=io.nekohasekai.sagernet.aidl.ISagerNetServiceCallback.Stub.asInterface(handle)
        val second=io.nekohasekai.sagernet.aidl.ISagerNetServiceCallback.Stub.asInterface(handle)
        assertNotSame(first,second);assertSame(first.asBinder(),second.asBinder())
        val server=BaseService.Binder()
        try {
            server.registerCallback(first,2);server.registerCallback(second,3)
            assertEquals(1,server.callbackIdMap.size);assertEquals(3,server.callbackIdMap[handle])
            assertFalse(server.callbackIdMap.containsValue(2))
            server.registerCallback(second,2);assertEquals(2,server.callbackIdMap[first.asBinder()])
            server.unregisterCallback(first);assertTrue(server.callbackIdMap.isEmpty())
        } finally {server.close()}
    }
    @Test fun lateNativeSuccessCannotReplaceNewerTimeout() {
        val journal=io.nekohasekai.sagernet.ui.diagnostics.ConnectionDiagnosticJournal
        val timeout=io.nekohasekai.sagernet.ui.diagnostics.ConnectionDiagnostic(77,2000,
            io.nekohasekai.sagernet.ui.diagnostics.DiagnosticStage.URL_TEST,
            io.nekohasekai.sagernet.group.SubscriptionFailureCategory.TIMEOUT)
        try {
            journal.clear();journal.write(timeout)
            journal.write(timeout.copy(at=1000,category=null,elapsed=10))
            assertEquals(timeout,journal.read(77))
        } finally {journal.clear()}
    }
    @Test fun statisticsDefaultMatchesPreferenceAndExplicitOffIsPreserved() {
        val store=io.nekohasekai.sagernet.database.DataStore.configurationStore
        val old=store.getString(io.nekohasekai.sagernet.Key.SPEED_INTERVAL)
        try {
            store.remove(io.nekohasekai.sagernet.Key.SPEED_INTERVAL)
            assertEquals(1000,io.nekohasekai.sagernet.database.DataStore.speedInterval)
            io.nekohasekai.sagernet.database.DataStore.speedInterval=0
            assertEquals(0,io.nekohasekai.sagernet.database.DataStore.speedInterval)
        } finally {if(old==null)store.remove(io.nekohasekai.sagernet.Key.SPEED_INTERVAL) else store.putString(io.nekohasekai.sagernet.Key.SPEED_INTERVAL,old)}
    }
    @Test fun updaterLogIsMultilineAndNeverTrapsActionFocus() {
        val app=RuntimeEnvironment.getApplication()
        val controller=Robolectric.buildActivity(MainActivity::class.java,Intent(app,MainActivity::class.java)
            .putExtra("tv_tools",true).putExtra("tv_destination",R.id.nav_app_updates)).setup().visible()
        try {
            val activity=controller.get();activity.supportFragmentManager.executePendingTransactions()
            val fragment=activity.supportFragmentManager.findFragmentById(R.id.fragment_holder) as AppUpdateFragment
            val status=activity.findViewById<android.widget.TextView>(R.id.update_status)
            assertTrue(status.minLines>=8);assertFalse(status.isFocusable);assertFalse(status.isTextSelectable)
            assertFalse(activity.findViewById<android.view.View>(R.id.update_log_scroll).isFocusable)
            val check=activity.findViewById<android.view.View>(R.id.update_check)
            val versions=activity.findViewById<android.view.View>(R.id.update_versions)
            val download=activity.findViewById<android.view.View>(R.id.update_download)
            val install=activity.findViewById<android.view.View>(R.id.update_install)
            val stable=activity.findViewById<android.view.View>(R.id.update_stable)
            assertTrue(check.isFocusable);assertFalse(check.isFocusableInTouchMode)
            assertTrue(versions.isFocusable);assertFalse(versions.isFocusableInTouchMode)
            assertTrue(download.isFocusable);assertFalse(download.isFocusableInTouchMode)
            assertTrue(install.isFocusable);assertFalse(install.isFocusableInTouchMode)
            assertTrue(stable.isFocusable);assertFalse(stable.isFocusableInTouchMode)
            assertEquals(R.id.update_details,check.nextFocusDownId)
            assertEquals(R.id.update_versions,activity.findViewById<android.view.View>(R.id.update_details).nextFocusDownId)
            download.isEnabled=true;fragment.updateFocusOrder()
            assertEquals(R.id.update_download,check.nextFocusDownId)
            assertEquals(R.id.update_check,download.nextFocusUpId)
            assertEquals(R.id.update_details,download.nextFocusDownId)
            status.text="one\ntwo\nthree\nfour\nfive\nsix\nseven\neight"
            activity.findViewById<android.view.View>(R.id.update_details).performClick()
            val dialog=org.robolectric.shadows.ShadowDialog.getLatestDialog()
            assertEquals(status.text.toString(),dialog.findViewById<android.widget.TextView>(android.R.id.message).text.toString())
        } finally {controller.pause().stop().destroy()}
    }
    @Test fun coldTvLaunchCreatesBrowseAndNeverStartsChooser() {
        TvUiPreferences.phoneMode = false
        val controller = Robolectric.buildActivity(MainActivityTv::class.java)
        try {
            controller.setup().visible()
            controller.get().supportFragmentManager.executePendingTransactions()
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(controller.get().supportFragmentManager.findFragmentById(R.id.tv_container) is MainBrowseFragment)
            assertNull(shadowOf(controller.get()).nextStartedActivity)
        } finally { controller.pause().stop().destroy() }
    }
    @Test fun savedPhoneModeStartsConfigurationWithoutSharingOrRedirecting() {
        TvUiPreferences.phoneMode = true
        val controller = Robolectric.buildActivity(MainActivity::class.java, Intent(Intent.ACTION_MAIN))
        try {
            controller.setup().visible()
            if (isPreview) org.robolectric.shadows.ShadowDialog.getLatestDialog()?.dismiss()
            controller.get().supportFragmentManager.executePendingTransactions()
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(controller.get().supportFragmentManager.findFragmentById(R.id.fragment_holder) is ConfigurationFragment)
            assertNull(shadowOf(controller.get()).nextStartedActivity)
            assertFalse(controller.get().isFinishing)
        } finally { controller.pause().stop().destroy() }
    }
    @Test fun ordinaryLauncherRedirectIsExplicitNotAShareIntent() {
        TvUiPreferences.phoneMode = false
        val controller = Robolectric.buildActivity(MainActivity::class.java, Intent(Intent.ACTION_MAIN))
        try {
            controller.create()
            val target = shadowOf(controller.get()).nextStartedActivity
            assertNotNull(target)
            assertEquals(MainActivityTv::class.java.name, target.component!!.className)
            assertNotEquals(Intent.ACTION_SEND, target.action)
            assertTrue(controller.get().isFinishing)
        } finally { controller.destroy() }
    }
    @Test @Config(qualifiers = "w390dp-h844dp-port")
    fun pickerDoesNotCreateMainInterfaceBeforeChoosingAndPhoneChoiceIsExplicit() {
        TvUiPreferences.phoneMode = true
        val controller = Robolectric.buildActivity(ModeSelectionActivity::class.java)
        try {
            controller.setup().visible()
            val activity = controller.get()
            assertNull(shadowOf(activity).nextStartedActivity)
            assertNull(activity.findViewById<android.view.View>(R.id.tv_container))
            assertNull(activity.findViewById<android.view.View>(R.id.fragment_holder))
            val phone = activity.findViewById<android.view.View>(R.id.mode_choose_phone)
            assertTrue(phone.hasFocus())
            phone.performClick(); phone.performClick()
            shadowOf(Looper.getMainLooper()).idle()
            val target = shadowOf(activity).nextStartedActivity
            assertEquals(MainActivity::class.java.name, target.component!!.className)
            assertTrue(target.getBooleanExtra("force_phone_mode", false))
            assertNull(shadowOf(activity).nextStartedActivity)
            assertTrue(activity.isFinishing)
        } finally { controller.pause().stop().destroy() }
    }
    @Test fun pickerRemembersTvFocusButStillWaitsForSelection() {
        TvUiPreferences.phoneMode = false
        val controller = Robolectric.buildActivity(ModeSelectionActivity::class.java)
        try {
            controller.setup().visible()
            val tv = controller.get().findViewById<android.view.View>(R.id.mode_choose_tv)
            assertTrue(tv.hasFocus())
            assertNull(shadowOf(controller.get()).nextStartedActivity)
            tv.performClick(); shadowOf(Looper.getMainLooper()).idle()
            assertEquals(MainActivityTv::class.java.name, shadowOf(controller.get()).nextStartedActivity.component!!.className)
            assertFalse(TvUiPreferences.phoneMode)
        } finally { controller.pause().stop().destroy() }
    }
    @Test fun pickerHasThreeCardsAndReleaseDoesNotChooseModeOrStartVpn() {
        TvUiPreferences.phoneMode=false
        val selected=io.nekohasekai.sagernet.database.DataStore.selectedProxy
        val state=io.nekohasekai.sagernet.database.DataStore.serviceState
        val controller=Robolectric.buildActivity(ModeSelectionActivity::class.java).setup().visible()
        try {
            val activity=controller.get()
            val version=activity.findViewById<android.widget.TextView>(R.id.mode_build_info).text.toString()
            assertEquals(activity.getString(R.string.mode_release_title,io.nekohasekai.sagernet.BuildConfig.VERSION_NAME),version)
            val tv=activity.findViewById<android.view.View>(R.id.mode_choose_tv)
            val phone=activity.findViewById<android.view.View>(R.id.mode_choose_phone)
            val release=activity.findViewById<android.view.View>(R.id.mode_release)
            val column=release.parent as android.view.ViewGroup
            assertEquals(listOf(release.id,tv.id,phone.id),(0 until column.childCount).map {column.getChildAt(it).id})
            assertTrue(tv.hasFocus())
            assertEquals(release.id,tv.nextFocusUpId);assertEquals(tv.id,release.nextFocusDownId)
            assertEquals(phone.id,tv.nextFocusDownId);assertEquals(tv.id,phone.nextFocusUpId)
            release.performClick()
            val target=shadowOf(activity).nextStartedActivity
            assertEquals(ReleaseNotesActivity::class.java.name,target.component!!.className)
            assertFalse(activity.isFinishing);assertFalse(TvUiPreferences.phoneMode)
            assertEquals(selected,io.nekohasekai.sagernet.database.DataStore.selectedProxy)
            assertEquals(state,io.nekohasekai.sagernet.database.DataStore.serviceState)
        } finally {controller.pause().stop().destroy()}
    }
    @Test fun bundledReleaseNotesShowActualBuildAndOpenFullAboutWithoutSelectingMode() {
        TvUiPreferences.phoneMode=false
        val selected=io.nekohasekai.sagernet.database.DataStore.selectedProxy
        val state=io.nekohasekai.sagernet.database.DataStore.serviceState
        val controller=Robolectric.buildActivity(ReleaseNotesActivity::class.java).setup().visible()
        try {
            val activity=controller.get()
            val build=activity.findViewById<android.widget.TextView>(R.id.release_build_info).text.toString()
            assertTrue(build.contains(io.nekohasekai.sagernet.BuildConfig.VERSION_NAME))
            assertTrue(build.contains(io.nekohasekai.sagernet.BuildConfig.VERSION_CODE.toString()))
            assertTrue(build.contains(io.nekohasekai.sagernet.BuildConfig.BUILD_COMMIT.take(8)))
            assertTrue(build.contains(io.nekohasekai.sagernet.BuildConfig.BUILD_RUN_NUMBER))
            for((id,text) in listOf(R.id.release_changes to R.string.release_changes_body,R.id.release_checks to R.string.release_checks_body,R.id.release_limits to R.string.release_limits_body)) {
                val section=activity.findViewById<android.widget.TextView>(id)
                assertTrue(section.isFocusable);assertTrue(section.text.contains(activity.getString(text)))
            }
            val details=activity.findViewById<android.view.View>(R.id.release_about)
            assertEquals(R.id.release_about,activity.findViewById<android.view.View>(R.id.release_back).nextFocusDownId)
            details.performClick()
            val target=shadowOf(activity).nextStartedActivity
            assertEquals(MainActivity::class.java.name,target.component!!.className)
            assertEquals(R.id.nav_about,target.getIntExtra("tv_destination",0));assertTrue(target.getBooleanExtra("tv_tools",false))
            assertFalse(TvUiPreferences.phoneMode);assertFalse(activity.isFinishing)
            assertEquals(selected,io.nekohasekai.sagernet.database.DataStore.selectedProxy)
            assertEquals(state,io.nekohasekai.sagernet.database.DataStore.serviceState)
            activity.findViewById<android.view.View>(R.id.release_back).performClick();assertTrue(activity.isFinishing)
        } finally {controller.pause().stop().destroy()}
    }
    @Test fun startupErrorShowsFullSafeDiagnosticDialogInsteadOfOnlyToast() {
        TvUiPreferences.phoneMode=false
        val before=io.nekohasekai.sagernet.database.DataStore.selectedProxy
        val controller=Robolectric.buildActivity(MainActivityTv::class.java).setup().visible()
        try {
            controller.get().supportFragmentManager.executePendingTransactions();shadowOf(Looper.getMainLooper()).idle()
            val fragment=controller.get().supportFragmentManager.findFragmentById(R.id.tv_container) as MainBrowseFragment
            io.nekohasekai.sagernet.ui.diagnostics.ConnectionDiagnosticJournal.clear()
            val method=MainBrowseFragment::class.java.getDeclaredMethod("updateService",io.nekohasekai.sagernet.bg.BaseService.State::class.java,String::class.java,String::class.java).apply {isAccessible=true}
            method.invoke(fragment,io.nekohasekai.sagernet.bg.BaseService.State.Stopped,"fixture","Unsupported V2Ray transport: XHTTP. secret-url-token")
            controller.get().supportFragmentManager.executePendingTransactions();shadowOf(Looper.getMainLooper()).idle()
            val entry=io.nekohasekai.sagernet.ui.diagnostics.ConnectionDiagnosticJournal.read(before)
            assertNotNull(entry)
            val text=io.nekohasekai.sagernet.ui.diagnostics.ConnectionDiagnosticReport.text(RuntimeEnvironment.getApplication(), entry)
            assertTrue(text.contains("NET_UNSUPPORTED"));assertFalse(text.contains("secret-url-token"))
            assertEquals(before,io.nekohasekai.sagernet.database.DataStore.selectedProxy)
        } finally {controller.pause().stop().destroy()}
    }
    @Test fun pickerBackDoesNotChooseOrLaunch() {
        val controller = Robolectric.buildActivity(ModeSelectionActivity::class.java).setup()
        try {
            controller.get().onBackPressedDispatcher.onBackPressed()
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(controller.get().isFinishing)
            assertNull(shadowOf(controller.get()).nextStartedActivity)
        } finally { controller.pause().stop().destroy() }
    }
    @Test @Config(qualifiers = "w390dp-h844dp-port")
    fun portraitTvLaunchKeepsActionOrderAndSystemRotation() {
        TvUiPreferences.phoneMode = false
        val controller = Robolectric.buildActivity(MainActivityTv::class.java)
        try {
            controller.setup().visible()
            controller.get().supportFragmentManager.executePendingTransactions()
            shadowOf(Looper.getMainLooper()).idle()
            val fragment = controller.get().supportFragmentManager.findFragmentById(R.id.tv_container) as MainBrowseFragment
            val row = fragment.adapter[0] as androidx.leanback.widget.ListRow
            val actions = row.adapter
            assertEquals(listOf(1L, 2L, 3L, 7L, 17L), (0 until actions.size()).map { (actions[it] as io.nekohasekai.sagernet.ui.tv.TvAction).id })
            val info = controller.get().packageManager.getActivityInfo(controller.get().componentName, 0)
            assertEquals(android.content.pm.ActivityInfo.SCREEN_ORIENTATION_FULL_USER, info.screenOrientation)
            assertTrue(controller.get().resources.getDimension(R.dimen.tv_browse_rows_margin_start) / controller.get().resources.displayMetrics.density < 40)
            assertNull(shadowOf(controller.get()).nextStartedActivity)
        } finally { controller.pause().stop().destroy() }
    }
    @Test fun launcherAndDeepLinkResolveToDifferentActivities() {
        val app = RuntimeEnvironment.getApplication()
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(app.packageName)
        val entries = app.packageManager.queryIntentActivities(launcher, 0)
        assertEquals(1, entries.size)
        assertEquals(ModeSelectionActivity::class.java.name, entries.single().activityInfo.name)
        val tv = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LEANBACK_LAUNCHER).setPackage(app.packageName)
        assertEquals(ModeSelectionActivity::class.java.name, app.packageManager.queryIntentActivities(tv, 0).single().activityInfo.name)
        val link = Intent(Intent.ACTION_VIEW, android.net.Uri.parse("sn://subscription?url=https%3A%2F%2Fexample.invalid%2Fdemo"))
            .addCategory(Intent.CATEGORY_BROWSABLE).setPackage(app.packageName)
        assertEquals(MainActivity::class.java.name, app.packageManager.queryIntentActivities(link, 0).single().activityInfo.name)
    }

    @Test fun advancedScreensFromTvDoNotSwitchSavedModeAndBackReturnsToTv() {
        TvUiPreferences.phoneMode = false
        val app = RuntimeEnvironment.getApplication()
        val intent = Intent(app, MainActivity::class.java).putExtra("tv_tools", true).putExtra("tv_destination", R.id.nav_configuration)
        val controller = Robolectric.buildActivity(MainActivity::class.java, intent)
        try {
            controller.setup().visible(); controller.get().supportFragmentManager.executePendingTransactions()
            assertFalse(TvUiPreferences.phoneMode)
            assertTrue(controller.get().supportFragmentManager.findFragmentById(R.id.fragment_holder) is ConfigurationFragment)
            controller.get().onBackPressedDispatcher.onBackPressed(); shadowOf(Looper.getMainLooper()).idle()
            assertTrue(controller.get().isFinishing)
        } finally { controller.pause().stop().destroy() }
    }
    @Test fun receivedProfilesReplaceQrWithProminentAcknowledgement() {
        TvUiPreferences.phoneMode = false
        val controller = Robolectric.buildActivity(MainActivityTv::class.java).setup().visible()
        try {
            val activity = controller.get()
            activity.supportFragmentManager.executePendingTransactions()
            val fragment = io.nekohasekai.sagernet.ui.tv.QrCodeTransferFragment()
            activity.supportFragmentManager.beginTransaction().replace(R.id.tv_container, fragment).addToBackStack("qr").commit()
            activity.supportFragmentManager.executePendingTransactions()
            fragment.acknowledgeImport(3)
            val dialog = org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog()
            assertTrue(dialog.isShowing)
            assertTrue(dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).hasFocus())
            dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).performClick(); shadowOf(Looper.getMainLooper()).idle()
            activity.supportFragmentManager.executePendingTransactions()
            assertTrue(activity.supportFragmentManager.findFragmentById(R.id.tv_container) is MainBrowseFragment)
        } finally { controller.pause().stop().destroy() }
    }
    @Test fun trafficCountersUpdateConnectionCardAndPreserveActionOrder() {
        TvUiPreferences.phoneMode = false
        val controller = Robolectric.buildActivity(MainActivityTv::class.java).setup().visible()
        try {
            controller.get().supportFragmentManager.executePendingTransactions()
            val fragment = controller.get().supportFragmentManager.findFragmentById(R.id.tv_container) as MainBrowseFragment
            fragment.updateTraffic(io.nekohasekai.sagernet.aidl.SpeedDisplayData(txRateProxy = 2048, rxRateProxy = 4096, txTotal = 8192, rxTotal = 16384))
            val row = (0 until fragment.adapter.size()).map { fragment.adapter[it] as androidx.leanback.widget.ListRow }.single { it.headerItem.id == 3L }
            val status = row.adapter[0] as io.nekohasekai.sagernet.ui.tv.TvConnectionCard
            assertEquals(8L, status.id)
            val context = controller.get()
            assertEquals(context.getString(R.string.diagnostic_sent, android.text.format.Formatter.formatFileSize(context, 8192L)), status.sent)
            assertEquals(context.getString(R.string.diagnostic_received, android.text.format.Formatter.formatFileSize(context, 16384L)), status.received)
            assertTrue(status.sent.contains("↑")); assertTrue(status.received.contains("↓")); assertTrue(status.result.isNotBlank())
            val quality=row.adapter[1] as io.nekohasekai.sagernet.ui.tv.TvQualityCard
            assertEquals(16L,quality.id)
            assertEquals(context.getString(R.string.tv_quality_rates,android.text.format.Formatter.formatFileSize(context,2048L),android.text.format.Formatter.formatFileSize(context,4096L)),quality.traffic)
            fragment.updateTraffic(io.nekohasekai.sagernet.aidl.SpeedDisplayData(txRateProxy=6000,rxRateProxy=10000))
            val changed=row.adapter[1] as io.nekohasekai.sagernet.ui.tv.TvQualityCard
            assertNotEquals(quality.traffic,changed.traffic)
            assertTrue(io.nekohasekai.sagernet.ui.tv.TvRowDiff.areItemsTheSame(quality,changed))
            assertFalse(io.nekohasekai.sagernet.ui.tv.TvRowDiff.areContentsTheSame(quality,changed))
            val presenter=io.nekohasekai.sagernet.ui.tv.QualityCardPresenter()
            val holder=presenter.onCreateViewHolder(android.widget.FrameLayout(context)) as io.nekohasekai.sagernet.ui.tv.QualityCardPresenter.Holder
            presenter.onBindViewHolder(holder,changed)
            assertEquals(listOf(2,1,1,1),holder.lines.map {it.maxLines})
            val actions = (fragment.adapter[0] as androidx.leanback.widget.ListRow).adapter
            assertEquals(listOf(1L, 2L, 3L, 7L, 17L), (0 until actions.size()).map { (actions[it] as io.nekohasekai.sagernet.ui.tv.TvAction).id })
        } finally { controller.pause().stop().destroy() }
    }
    @Test fun tvHomeActionLeavesAppWithoutSharingOrDisconnectCommand() {
        TvUiPreferences.phoneMode = false
        val controller = Robolectric.buildActivity(MainActivityTv::class.java).setup().visible()
        try {
            controller.get().supportFragmentManager.executePendingTransactions()
            val fragment = controller.get().supportFragmentManager.findFragmentById(R.id.tv_container) as MainBrowseFragment
            fragment.openHome()
            val target = shadowOf(controller.get()).nextStartedActivity
            assertEquals(Intent.ACTION_MAIN, target.action); assertTrue(target.hasCategory(Intent.CATEGORY_HOME))
            assertFalse(controller.get().isFinishing)
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun tcpLatencyChecksListeningLocalPortWithoutInternet() {
        SagerNet.underlyingNetwork = null
        java.net.ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress()).use { server ->
            val bean = io.nekohasekai.sagernet.fmt.socks.SOCKSBean().apply { serverAddress = server.inetAddress.hostAddress; serverPort = server.localPort }
            val profile = io.nekohasekai.sagernet.database.ProxyEntity().putBean(bean)
            val latency = kotlinx.coroutines.runBlocking { io.nekohasekai.sagernet.ui.tv.TvDiagnostics.tcp(profile) }
            assertTrue(latency >= 0)
        }
    }
    @Test fun tcpLatencyRejectsClosedLocalPort() {
        SagerNet.underlyingNetwork = null
        val address = java.net.InetAddress.getLoopbackAddress()
        val port = java.net.ServerSocket(0, 1, address).use { it.localPort }
        val bean = io.nekohasekai.sagernet.fmt.socks.SOCKSBean().apply { serverAddress = address.hostAddress; serverPort = port }
        val profile = io.nekohasekai.sagernet.database.ProxyEntity().putBean(bean)
        assertTrue(runCatching { kotlinx.coroutines.runBlocking { io.nekohasekai.sagernet.ui.tv.TvDiagnostics.tcp(profile) } }.isFailure)
    }

    private fun checkTvDestination(id: Int, expected: Class<*>) {
        TvUiPreferences.phoneMode = false
        kotlinx.coroutines.runBlocking(kotlinx.coroutines.Dispatchers.IO) { io.nekohasekai.sagernet.database.DataStore.currentGroup() }
        val app = RuntimeEnvironment.getApplication()
        val intent = Intent(app, MainActivity::class.java).putExtra("tv_tools", true).putExtra("tv_destination", id)
        val controller = Robolectric.buildActivity(MainActivity::class.java, intent)
        try {
            controller.setup().visible(); controller.get().supportFragmentManager.executePendingTransactions()
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(expected.isInstance(controller.get().supportFragmentManager.findFragmentById(R.id.fragment_holder)))
            assertFalse(TvUiPreferences.phoneMode)
            controller.get().onBackPressedDispatcher.onBackPressed(); shadowOf(Looper.getMainLooper()).idle()
            assertTrue(controller.get().isFinishing)
        } finally { controller.pause().stop().destroy() }
    }
    @Test fun tvGroupScreenStartsAndReturnsDirectly() = checkTvDestination(R.id.nav_group, GroupFragment::class.java)
    @Test fun tvRouteScreenStartsAndReturnsDirectly() = checkTvDestination(R.id.nav_route, RouteFragment::class.java)
    @Test fun tvSettingsScreenStartsAndReturnsDirectly() = checkTvDestination(R.id.nav_settings, SettingsFragment::class.java)
    @Test fun tvToolsScreenStartsAndReturnsDirectly() = checkTvDestination(R.id.nav_tools, ToolsFragment::class.java)
    @Test fun warmTvToolsIntentNavigatesExistingSingleTaskWithoutChangingMode() {
        TvUiPreferences.phoneMode = false
        val app = RuntimeEnvironment.getApplication()
        val controller = Robolectric.buildActivity(MainActivity::class.java, Intent(app, MainActivity::class.java).putExtra("tv_tools", true)).setup().visible()
        try {
            controller.newIntent(Intent(app, MainActivity::class.java).putExtra("tv_tools", true).putExtra("tv_destination", R.id.nav_route))
            controller.get().supportFragmentManager.executePendingTransactions()
            assertTrue(controller.get().supportFragmentManager.findFragmentById(R.id.fragment_holder) is RouteFragment)
            assertFalse(TvUiPreferences.phoneMode)
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun repeatedServiceBinderDeliveryRegistersOnlyOnceAndLateDeliveryIsIgnored() {
        val app = RuntimeEnvironment.getApplication()
        var registered = 0
        val fake = object : io.nekohasekai.sagernet.aidl.ISagerNetService.Stub() {
            override fun getState() = 0
            override fun getProfileName() = "test"
            override fun registerCallback(cb: io.nekohasekai.sagernet.aidl.ISagerNetServiceCallback, id: Int) { registered++ }
            override fun unregisterCallback(cb: io.nekohasekai.sagernet.aidl.ISagerNetServiceCallback) { }
            override fun urlTest() = 1
            override fun testConnectionReport() = io.nekohasekai.sagernet.group.ConnectionTestResult(0, 1234, 1).encode()
            override fun getDiagnosticSnapshotJson() = "{}"
            override fun getRecentCoreLogsJson(maxLines: Int) = "[]"
            override fun resetUpstreamConnections() {}
            override fun resetFailoverChain() {}
            override fun handOffDiagnosticMcpToUi() = 0
            override fun stopDiagnosticMcp() {}
        }
        val cls = io.nekohasekai.sagernet.bg.SagerConnection.serviceClass
        val component = ComponentName(app, cls)
        val intent = Intent(app, cls).setAction(Action.SERVICE)
        shadowOf(app).setComponentNameAndServiceForBindServiceForIntent(intent, component, fake)
        val connection = io.nekohasekai.sagernet.bg.SagerConnection(2, true)
        connection.connect(app, null)
        shadowOf(Looper.getMainLooper()).idle()
        connection.onServiceConnected(component, fake); connection.onServiceConnected(component, fake)
        assertEquals(1, registered)
        connection.disconnect(app)
        connection.onServiceConnected(component, fake)
        assertEquals(1, registered); assertNull(connection.service)
    }


    @Test fun coldTvFocusStartsAtConnectAndExitActionsAreLast() {
        TvUiPreferences.phoneMode = false
        val controller = Robolectric.buildActivity(MainActivityTv::class.java).setup().visible()
        try {
            controller.get().supportFragmentManager.executePendingTransactions(); shadowOf(Looper.getMainLooper()).idle()
            val fragment = controller.get().supportFragmentManager.findFragmentById(R.id.tv_container) as MainBrowseFragment
            val focus = MainBrowseFragment::class.java.getDeclaredField("focusedId").apply { isAccessible = true }
            assertEquals(1L, focus.getLong(fragment))
            val toolsRow=(0 until fragment.adapter.size()).map {fragment.adapter[it] as androidx.leanback.widget.ListRow}
                .single {it.headerItem.id==4L}
            assertEquals(fragment.adapter.size()-2,(0 until fragment.adapter.size()).indexOfFirst {fragment.adapter[it]===toolsRow})
            val tools=toolsRow.adapter
            assertEquals(listOf(4L,5L,15L,11L,22L,24L,25L,26L,23L,6L,13L,14L),(0 until tools.size()).map {(tools[it] as io.nekohasekai.sagernet.ui.tv.TvAction).id})
            val capabilities=fragment.adapter[fragment.adapter.size()-1] as androidx.leanback.widget.ListRow
            assertEquals(2L,capabilities.headerItem.id)
            assertEquals(10L,(capabilities.adapter[0] as io.nekohasekai.sagernet.ui.tv.TvAction).id)
            assertTrue((1 until capabilities.adapter.size()).all {capabilities.adapter[it] is io.nekohasekai.sagernet.ui.tv.TvFunctionCard})
        } finally { controller.pause().stop().destroy() }
    }
    @Test fun tvTrafficDoesNotNotifyOtherScrollingRows() {
        TvUiPreferences.phoneMode = false
        val controller = Robolectric.buildActivity(MainActivityTv::class.java).setup().visible()
        try {
            controller.get().supportFragmentManager.executePendingTransactions()
            val fragment = controller.get().supportFragmentManager.findFragmentById(R.id.tv_container) as MainBrowseFragment
            var updates = 0
            for(row in (0 until fragment.adapter.size()).map {fragment.adapter[it] as androidx.leanback.widget.ListRow}.filter {it.headerItem.id!=3L}) row.adapter.registerObserver(object : androidx.leanback.widget.ObjectAdapter.DataObserver() {
                override fun onChanged() { updates++ }
                override fun onItemRangeChanged(positionStart: Int, itemCount: Int) { updates++ }
            })
            repeat(10) { fragment.updateTraffic(io.nekohasekai.sagernet.aidl.SpeedDisplayData(txRateProxy=it.toLong()*9999999)) }
            assertEquals(0, updates)
        } finally { controller.pause().stop().destroy() }
    }
    @Test fun closeAppConfirmationDefaultsToCancelAndDoesNotDisconnectVpn() {
        TvUiPreferences.phoneMode = false
        val controller = Robolectric.buildActivity(MainActivityTv::class.java).setup().visible()
        try {
            controller.get().supportFragmentManager.executePendingTransactions()
            val dialog=AppLifecycleActions.confirm(controller.get(),false)
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(dialog.getButton(android.app.AlertDialog.BUTTON_NEGATIVE).hasFocus())
            val app=RuntimeEnvironment.getApplication()
            val before=shadowOf(app).broadcastIntents.count { it.action==Action.CLOSE }
            dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(controller.get().isFinishing)
            assertEquals(before,shadowOf(app).broadcastIntents.count { it.action==Action.CLOSE })
        } finally { controller.pause().stop().destroy() }
    }
    @Test fun restartIntentsKeepExplicitModeAndNeverOpenShareChooser() {
        val app=RuntimeEnvironment.getApplication()
        for(phone in listOf(false,true)) {
            val intent=AppLifecycleActions.restartIntent(app,phone)
            assertEquals(if(phone) MainActivity::class.java.name else MainActivityTv::class.java.name,intent.component!!.className)
            assertEquals(phone,intent.getBooleanExtra("force_phone_mode",false))
            assertTrue(intent.flags and Intent.FLAG_ACTIVITY_CLEAR_TASK != 0)
            assertNotEquals(Intent.ACTION_SEND,intent.action)
        }
    }
    @Test fun smartphoneLifecycleActionsAreAtEndOfDrawerAndOpenConfirmation() {
        TvUiPreferences.phoneMode = true
        val controller=Robolectric.buildActivity(MainActivity::class.java,Intent(RuntimeEnvironment.getApplication(),MainActivity::class.java).putExtra("force_phone_mode",true)).setup().visible()
        try {
            if (isPreview) org.robolectric.shadows.ShadowDialog.getLatestDialog()?.dismiss()
            controller.get().supportFragmentManager.executePendingTransactions()
            val menu=controller.get().navigation.menu
            assertEquals(R.id.nav_restart_app,menu.getItem(menu.size()-2).itemId)
            assertEquals(R.id.nav_close_app,menu.getItem(menu.size()-1).itemId)
            assertTrue(controller.get().onNavigationItemSelected(menu.findItem(R.id.nav_restart_app)))
            shadowOf(Looper.getMainLooper()).idle()
            val dialog=org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog()
            assertTrue(dialog.isShowing);assertTrue(dialog.getButton(android.app.AlertDialog.BUTTON_NEGATIVE).hasFocus())
            dialog.dismiss()
        } finally { controller.pause().stop().destroy() }
    }
    @Test fun promotionsFromTvIsLocalAndBackReturnsWithoutBrowserLaunch() = checkTvDestination(R.id.nav_tuiguang,PromotionsFragment::class.java)

    @Test fun confirmedRestartRestartsOnlyUiInTvModeWithoutDisconnectCommand() {
        TvUiPreferences.phoneMode=false;PhoenixUiShadow.restarted=null
        val controller=Robolectric.buildActivity(MainActivityTv::class.java).setup().visible()
        try {
            controller.get().supportFragmentManager.executePendingTransactions()
            val app=RuntimeEnvironment.getApplication()
            val before=shadowOf(app).broadcastIntents.count { it.action==Action.CLOSE }
            val dialog=AppLifecycleActions.confirm(controller.get(),true)
            shadowOf(Looper.getMainLooper()).idle()
            dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(MainActivityTv::class.java.name,PhoenixUiShadow.restarted!!.component!!.className)
            assertEquals(before,shadowOf(app).broadcastIntents.count { it.action==Action.CLOSE })
            assertFalse(TvUiPreferences.phoneMode)
        } finally { controller.pause().stop().destroy() }
    }
    @Test fun aboutFromTvStartsLocallyAndKeepsTvPreference() = checkTvDestination(R.id.nav_about,AboutFragment::class.java)
    @Test fun tvTopAddAndEmptyProfileCardOpenSameChooserNotQrTransfer() {
        TvUiPreferences.phoneMode = false
        val controller = Robolectric.buildActivity(MainActivityTv::class.java).setup().visible()
        try {
            val activity = controller.get()
            activity.supportFragmentManager.executePendingTransactions(); shadowOf(Looper.getMainLooper()).idle()
            val fragment = activity.supportFragmentManager.findFragmentById(R.id.tv_container) as MainBrowseFragment
            val row = fragment.adapter[0] as androidx.leanback.widget.ListRow
            val add = row.adapter[2] as io.nekohasekai.sagernet.ui.tv.TvAction
            assertEquals(3L, add.id); assertTrue(add.available)
            assertEquals(activity.getString(R.string.add_profile), add.title)
            val click = fragment.onItemViewClickedListener!!
            click.onItemClicked(null, add, null, row)
            shadowOf(Looper.getMainLooper()).idle()
            val first = org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog()
            assertTrue(first.isShowing); assertEquals(9, first.listView.adapter.count)
            val firstLabels = (0 until first.listView.adapter.count).map { first.listView.adapter.getItem(it).toString() }
            assertSame(fragment, activity.supportFragmentManager.findFragmentById(R.id.tv_container))
            first.dismiss(); shadowOf(Looper.getMainLooper()).idle()
            click.onItemClicked(null, io.nekohasekai.sagernet.ui.tv.TvEmptyHint(activity.getString(R.string.tv_empty)), null, fragment.adapter[2] as androidx.leanback.widget.ListRow)
            shadowOf(Looper.getMainLooper()).idle()
            val second = org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog()
            assertTrue(second.isShowing)
            assertEquals(firstLabels, (0 until second.listView.adapter.count).map { second.listView.adapter.getItem(it).toString() })
            assertSame(fragment, activity.supportFragmentManager.findFragmentById(R.id.tv_container))
        } finally { controller.pause().stop().destroy() }
    }
    @Test fun tvAddRemainsInTopRowAfterProfilesAppearAndOpensFullManualList() {
        TvUiPreferences.phoneMode = false
        val controller = Robolectric.buildActivity(MainActivityTv::class.java).setup().visible()
        try {
            val activity = controller.get()
            activity.supportFragmentManager.executePendingTransactions(); shadowOf(Looper.getMainLooper()).idle()
            val fragment = activity.supportFragmentManager.findFragmentById(R.id.tv_container) as MainBrowseFragment
            MainBrowseFragment::class.java.getDeclaredField("profiles").apply { isAccessible = true }
                .set(fragment, listOf(io.nekohasekai.sagernet.ui.tv.TvProfileCard(123, "Existing", "VLESS", "example.com", false, null)))
            MainBrowseFragment::class.java.getDeclaredMethod("refreshCards").apply { isAccessible = true }.invoke(fragment)
            val row = fragment.adapter[0] as androidx.leanback.widget.ListRow
            val add = row.adapter[2] as io.nekohasekai.sagernet.ui.tv.TvAction
            assertEquals(3L, add.id); assertTrue(add.available)
            fragment.onItemViewClickedListener!!.onItemClicked(null, add, null, row)
            shadowOf(Looper.getMainLooper()).idle()
            val chooser = org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog()
            val entries = io.nekohasekai.sagernet.ui.tv.TvProfileAddCatalog.entries(activity)
            val index = entries.indexOfFirst { it.id == io.nekohasekai.sagernet.ui.tv.TvProfileAddCatalog.MANUAL }
            chooser.listView.performItemClick(android.view.View(activity), index, index.toLong())
            shadowOf(Looper.getMainLooper()).idle()
            val manual = org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog()
            assertTrue(manual.isShowing); assertEquals(17, manual.listView.adapter.count)
            val all = ProfileCreationActions.manualEntries(activity)
            val customIndex = all.indexOfFirst { it.id == R.id.action_new_config }
            manual.listView.performItemClick(android.view.View(activity), customIndex, customIndex.toLong())
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(moe.matsuri.nb4a.proxy.config.ConfigSettingActivity::class.java.name,
                shadowOf(activity).nextStartedActivity!!.component!!.className)
            assertFalse(TvUiPreferences.phoneMode)
        } finally { controller.pause().stop().destroy() }
    }
    @Test fun tvPhoneReceivingRequiresExplicitChooserSelection() {
        TvUiPreferences.phoneMode = false
        val controller = Robolectric.buildActivity(MainActivityTv::class.java).setup().visible()
        try {
            val activity = controller.get()
            activity.supportFragmentManager.executePendingTransactions(); shadowOf(Looper.getMainLooper()).idle()
            val fragment = activity.supportFragmentManager.findFragmentById(R.id.tv_container) as MainBrowseFragment
            val row = fragment.adapter[0] as androidx.leanback.widget.ListRow
            fragment.onItemViewClickedListener!!.onItemClicked(null, row.adapter[2], null, row)
            shadowOf(Looper.getMainLooper()).idle()
            val chooser = org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog()
            assertSame(fragment, activity.supportFragmentManager.findFragmentById(R.id.tv_container))
            val index = io.nekohasekai.sagernet.ui.tv.TvProfileAddCatalog.entries(activity)
                .indexOfFirst { it.id == io.nekohasekai.sagernet.ui.tv.TvProfileAddCatalog.PHONE }
            chooser.listView.performItemClick(android.view.View(activity), index, index.toLong())
            shadowOf(Looper.getMainLooper()).idle(); activity.supportFragmentManager.executePendingTransactions()
            assertTrue(activity.supportFragmentManager.findFragmentById(R.id.tv_container) is io.nekohasekai.sagernet.ui.tv.QrCodeTransferFragment)
        } finally { controller.pause().stop().destroy() }
    }
    @Test fun phonePlusStillDispatchesEverySharedManualEditor() {
        TvUiPreferences.phoneMode = true
        val controller = Robolectric.buildActivity(MainActivity::class.java,
            Intent(RuntimeEnvironment.getApplication(), MainActivity::class.java).putExtra("force_phone_mode", true)).setup().visible()
        try {
            val activity = controller.get()
            activity.supportFragmentManager.executePendingTransactions(); shadowOf(Looper.getMainLooper()).idle()
            val fragment = activity.supportFragmentManager.findFragmentById(R.id.fragment_holder) as ConfigurationFragment
            val source = ProfileCreationActions.addMenu(activity)
            for (entry in ProfileCreationActions.manualEntries(activity)) {
                assertTrue(fragment.onMenuItemClick(source.findItem(entry.id)))
                val actual = shadowOf(activity).nextStartedActivity!!
                val expected = ProfileCreationActions.intent(activity, entry.id)!!
                assertEquals(expected.component, actual.component)
                assertEquals(expected.getBooleanExtra("vless", false), actual.getBooleanExtra("vless", false))
            }
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun completeGroupRoundTripRemapsInternalChainsWithoutDroppingProfiles() = kotlinx.coroutines.runBlocking {
        val source = io.nekohasekai.sagernet.database.GroupManager.createGroup(io.nekohasekai.sagernet.database.ProxyGroup(name="Group roundtrip",isSelector=true))
        val originals = (0..1).map { index -> io.nekohasekai.sagernet.database.ProfileManager.createProfile(source.id,
            io.nekohasekai.sagernet.fmt.socks.SOCKSBean().apply { initializeDefaultValues(); name="Profile $index"; serverPort=1080+index }) }
        io.nekohasekai.sagernet.database.ProfileManager.createProfile(source.id,
            io.nekohasekai.sagernet.fmt.internal.ChainBean().apply { initializeDefaultValues(); proxies=originals.map { it.id } })
        source.frontProxy=originals[0].id
        io.nekohasekai.sagernet.database.SagerDatabase.groupDao.updateGroup(source)
        val snapshot=io.nekohasekai.sagernet.ui.tv.TvGroupTransfer.exportGroup(source.id)
        assertEquals(3,snapshot.count)
        assertEquals(3,io.nekohasekai.sagernet.ui.tv.TvProfileImporter.importProfiles(snapshot.profiles))
        val target=io.nekohasekai.sagernet.database.DataStore.currentGroup()
        assertNotEquals(source.id,target.id);assertEquals(source.name,target.name);assertTrue(target.isSelector)
        val profiles=io.nekohasekai.sagernet.database.SagerDatabase.proxyDao.getByGroup(target.id)
        assertEquals(3,profiles.size)
        val socks=profiles.filter { it.socksBean!=null }
        assertEquals(socks.map { it.id },profiles.single { it.chainBean!=null }.chainBean!!.proxies)
        assertEquals(socks[0].id,target.frontProxy)
        assertTrue(socks.none { it.id in originals.map { old -> old.id } })
    }
    @Test fun groupExportRejectsExternalDependenciesRatherThanSilentlySkippingThem() = kotlinx.coroutines.runBlocking {
        val group=io.nekohasekai.sagernet.database.GroupManager.createGroup(io.nekohasekai.sagernet.database.ProxyGroup(name="External"))
        io.nekohasekai.sagernet.database.ProfileManager.createProfile(group.id,
            io.nekohasekai.sagernet.fmt.internal.ChainBean().apply { initializeDefaultValues(); proxies=listOf(Long.MAX_VALUE) })
        try { io.nekohasekai.sagernet.ui.tv.TvGroupTransfer.exportGroup(group.id);fail("Must refuse incomplete group") }
        catch (_:IllegalArgumentException) { }
    }
    @Test fun malformedGroupCannotCreatePartialGroup() = kotlinx.coroutines.runBlocking {
        val before=io.nekohasekai.sagernet.database.SagerDatabase.groupDao.allGroups().size
        val malformed=org.json.JSONObject().put("tunxbox_group",1).put("profiles",org.json.JSONArray().put(
            org.json.JSONObject().put("sourceId",1).put("link","sn://socks?invalid"))).toString()
        try { io.nekohasekai.sagernet.ui.tv.TvGroupTransfer.importGroup(malformed);fail("Must reject invalid profile") }
        catch (_:Exception) { }
        assertEquals(before,io.nekohasekai.sagernet.database.SagerDatabase.groupDao.allGroups().size)
    }
    @Test fun exportedGroupHasExplicitSendModeAndReceiverQrKeepsImportMode() {
        val receiver=io.nekohasekai.sagernet.ui.tv.TvTransferServer(bindAddress="127.0.0.1")
        try { assertEquals("import",android.net.Uri.parse(receiver.getAppQrData()).getQueryParameter("mode")) } finally { receiver.stop() }
        val sender=io.nekohasekai.sagernet.ui.tv.TvTransferServer(bindAddress="127.0.0.1",allowExport=true,
            exportProvider={io.nekohasekai.sagernet.ui.tv.TransferExport("socks://127.0.0.1:1080",1)})
        try { assertEquals("export",android.net.Uri.parse(sender.getAppQrData()).getQueryParameter("mode")) } finally { sender.stop() }
    }

@Test fun sharedLanDestinationNeverScansWithoutConsent() {
        TvUiPreferences.phoneMode = true
        val app = RuntimeEnvironment.getApplication()
        val controller = Robolectric.buildActivity(MainActivity::class.java,
            Intent(app, MainActivity::class.java).putExtra("tv_tools", true).putExtra("tv_destination", R.id.nav_lan_discovery))
        try {
            controller.setup().visible(); controller.get().supportFragmentManager.executePendingTransactions()
            val activity = controller.get()
            assertTrue(activity.supportFragmentManager.findFragmentById(R.id.fragment_holder) is io.nekohasekai.sagernet.ui.lan.LanDiscoveryFragment)
            val portField = activity.findViewById<android.widget.EditText>(R.id.lan_ports)
            val networkAction = activity.findViewById<android.widget.Button>(R.id.lan_network)
            assertEquals(io.nekohasekai.sagernet.ui.lan.LanScope.defaultPorts(io.nekohasekai.sagernet.database.DataStore.mixedPort).joinToString(","), portField.text.toString())
            assertTrue(portField.isFocusable); assertTrue(portField.isFocusableInTouchMode)
            assertEquals(R.id.lan_ports, networkAction.nextFocusDownId)
            assertTrue(portField.requestFocus())
            portField.dispatchKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_DPAD_UP))
            assertTrue(networkAction.hasFocus())
            networkAction.performClick()
            // AppCompat AlertDialog is a Dialog, not android.app.AlertDialog.
            val networkDialog = org.robolectric.shadows.ShadowDialog.getLatestDialog()
            assertNotNull("Refresh must open a dialog even without an eligible network", networkDialog)
            assertTrue(networkDialog.isShowing)
            networkDialog.dismiss()
            assertFalse(activity.findViewById<android.widget.CheckBox>(R.id.lan_consent).isChecked)
            assertFalse(activity.findViewById<android.widget.Button>(R.id.lan_scan).isEnabled)
            assertEquals(android.view.View.GONE, activity.findViewById<android.view.View>(R.id.lan_cancel).visibility)
            assertEquals(0, activity.findViewById<android.widget.LinearLayout>(R.id.lan_results).childCount)
            assertTrue("Save feedback must be focusable so ScrollView reveals it", activity.findViewById<android.widget.TextView>(R.id.lan_status).isFocusableInTouchMode)
            assertEquals("Global stats must not obscure LAN controls", android.view.View.GONE, activity.binding.stats.visibility)
            val action = activity.findViewById<android.widget.Button>(R.id.lan_scan)
            val enabled = intArrayOf(android.R.attr.state_enabled)
            val background = action.backgroundTintList!!.getColorForState(enabled, action.backgroundTintList!!.defaultColor)
            val foreground = action.textColors.getColorForState(enabled, action.currentTextColor)
            assertTrue("Enabled LAN action text must meet 4.5:1 contrast", androidx.core.graphics.ColorUtils.calculateContrast(foreground, background) >= 4.5)
        } finally { controller.pause().stop().destroy() }
    }
    @Test fun lanSaveIsTransactionalDuplicateSafeAndDoesNotSelectOrConnect() = kotlinx.coroutines.runBlocking {
        val db = io.nekohasekai.sagernet.database.SagerDatabase
        val group = io.nekohasekai.sagernet.database.GroupManager.createGroup(io.nekohasekai.sagernet.database.ProxyGroup(name = "LAN synthetic"))
        val selected = io.nekohasekai.sagernet.database.DataStore.selectedProxy
        val current = io.nekohasekai.sagernet.database.DataStore.currentProfile
        try {
            val candidate = io.nekohasekai.sagernet.ui.lan.ProxyCandidate("192.168.1.22", 1080, io.nekohasekai.sagernet.ui.lan.ProbeKind.SOCKS5_AUTH)
            val first = io.nekohasekai.sagernet.ui.lan.LanProfileStore.save(candidate, false, group.id, "Fixture", "test-user", "synthetic-password")
            val second = io.nekohasekai.sagernet.ui.lan.LanProfileStore.save(candidate, false, group.id, "Different label", "test-user", "synthetic-password")
            assertTrue(first.created); assertFalse(second.created); assertEquals(first.profile.id, second.profile.id)
            assertEquals(1, db.proxyDao.getByGroup(group.id).size)
            val bean = db.proxyDao.getByGroup(group.id).single().requireBean() as io.nekohasekai.sagernet.fmt.socks.SOCKSBean
            assertEquals("test-user", bean.username); assertEquals("synthetic-password", bean.password)
            assertEquals(selected, io.nekohasekai.sagernet.database.DataStore.selectedProxy)
            assertEquals(current, io.nekohasekai.sagernet.database.DataStore.currentProfile)
        } finally { db.proxyDao.deleteByGroup(group.id); db.groupDao.deleteById(group.id) }
    }
    @Test fun lanSaveRejectsSubscriptionAndPublicEndpoints() = kotlinx.coroutines.runBlocking {
        val db = io.nekohasekai.sagernet.database.SagerDatabase
        val group = io.nekohasekai.sagernet.database.ProxyGroup(name = "Managed", type = io.nekohasekai.sagernet.GroupType.SUBSCRIPTION,
            subscription = io.nekohasekai.sagernet.database.SubscriptionBean().apply { initializeDefaultValues() })
        group.id = db.groupDao.createGroup(group)
        try {
            for (host in listOf("192.168.1.22", "8.8.8.8")) {
                try {
                    io.nekohasekai.sagernet.ui.lan.LanProfileStore.save(io.nekohasekai.sagernet.ui.lan.ProxyCandidate(host, 1080,
                        io.nekohasekai.sagernet.ui.lan.ProbeKind.SOCKS5), false, group.id, "Fixture", "", "")
                    fail("Managed group or public endpoint must be rejected")
                } catch (_: IllegalArgumentException) { }
            }
            assertTrue(db.proxyDao.getByGroup(group.id).isEmpty())
        } finally { db.groupDao.deleteById(group.id) }
    }

    @Test fun lanStoreRejectsMissingAuthAndContradictoryProtocolBeforeSaving() = kotlinx.coroutines.runBlocking {
        val endpoint = io.nekohasekai.sagernet.ui.lan.ProxyCandidate("192.168.1.22", 1080, io.nekohasekai.sagernet.ui.lan.ProbeKind.SOCKS5_AUTH)
        for ((candidate, http, username) in listOf(Triple(endpoint, true, "user"), Triple(endpoint, false, ""),
            Triple(endpoint.copy(kind = io.nekohasekai.sagernet.ui.lan.ProbeKind.TCP_UNVERIFIED), false, ""),
            Triple(endpoint.copy(kind = io.nekohasekai.sagernet.ui.lan.ProbeKind.HTTP_AUTH), false, "user"))) {
            try { io.nekohasekai.sagernet.ui.lan.LanProfileStore.save(candidate, http, 0L, "Fixture", username, ""); fail("Invalid protocol/auth must fail") }
            catch (_: IllegalArgumentException) { }
        }
    }

    @Test fun previewWarningIsColdStartOnlyAndDoesNotReappearAfterRecreation() {
        TvUiPreferences.phoneMode = true
        val controller = Robolectric.buildActivity(MainActivity::class.java, Intent(Intent.ACTION_MAIN)).setup().visible()
        try {
            controller.get().supportFragmentManager.executePendingTransactions(); shadowOf(Looper.getMainLooper()).idle()
            val first = org.robolectric.shadows.ShadowDialog.getLatestDialog()
            if (io.nekohasekai.sagernet.ktx.isPreview) {
                assertNotNull(first); assertTrue(first!!.isShowing)
                first.dismiss()
            }
            controller.recreate().visible()
            controller.get().supportFragmentManager.executePendingTransactions(); shadowOf(Looper.getMainLooper()).idle()
            val restored = org.robolectric.shadows.ShadowDialog.getLatestDialog()
            val message = restored?.findViewById<android.widget.TextView>(android.R.id.message)?.text?.toString()
            assertFalse("Rotation must not display a fresh preview warning", restored?.isShowing == true && message == controller.get().getString(R.string.preview_version_hint))
        } finally { controller.pause().stop().destroy() }
    }

@Test @Config(qualifiers = "ru-land")
    fun phoneSubscriptionFailureIsPersistentLocalizedAndPrivate() {
        TvUiPreferences.phoneMode = true
        val controller = Robolectric.buildActivity(MainActivity::class.java, Intent(Intent.ACTION_MAIN)).setup().visible()
        var task: kotlinx.coroutines.Job? = null
        try {
            if (isPreview) org.robolectric.shadows.ShadowDialog.getLatestDialog()?.dismiss()
            val activity = controller.get()
            activity.supportFragmentManager.executePendingTransactions(); shadowOf(Looper.getMainLooper()).idle()
            val callback = io.nekohasekai.sagernet.group.GroupInterfaceAdapter(activity)
            task = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Main.immediate).launch {
                callback.onUpdateFailure(io.nekohasekai.sagernet.database.ProxyGroup(name="Synthetic"),
                    "Get https://example.invalid/sub/synthetic-token: x509 certificate has expired; password=synthetic-pass")
            }
            shadowOf(Looper.getMainLooper()).idle()
            val dialog = org.robolectric.shadows.ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
            assertTrue(dialog.isShowing)
            val text = dialog.findViewById<android.widget.TextView>(android.R.id.message)!!.text.toString()
            assertTrue(text.contains("SUB_TLS_TIME")); assertTrue(text.contains("Сертификат"))
            assertFalse(text.contains("synthetic-token")); assertFalse(text.contains("synthetic-pass")); assertFalse(text.contains("example.invalid"))
            assertTrue(task!!.isCompleted) // No update lock held while the user reads the dialog.
            controller.pause().stop(); shadowOf(Looper.getMainLooper()).idle()
            assertFalse(dialog.isShowing)
        } finally { task?.cancel(); controller.destroy() }
    }
    @Test fun tvSubscriptionFailureShowsActionableDialogNotGenericToast() {
        TvUiPreferences.phoneMode = false
        val controller = Robolectric.buildActivity(MainActivityTv::class.java).setup().visible()
        var task: kotlinx.coroutines.Job? = null
        try {
            val activity=controller.get()
            activity.supportFragmentManager.executePendingTransactions(); shadowOf(Looper.getMainLooper()).idle()
            val fragment=activity.supportFragmentManager.findFragmentById(R.id.tv_container) as MainBrowseFragment
            val callback=MainBrowseFragment::class.java.getDeclaredField("subscriptionInterface").apply { isAccessible=true }
                .get(fragment) as io.nekohasekai.sagernet.database.GroupManager.Interface
            task=kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Main.immediate).launch {
                callback.onUpdateFailure(io.nekohasekai.sagernet.database.ProxyGroup(name="Synthetic"),
                    "https://example.invalid/sub/synthetic-token: reality verification failed")
            }
            shadowOf(Looper.getMainLooper()).idle()
            val dialog=org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog()
            assertTrue(dialog.isShowing)
            val text=dialog.findViewById<android.widget.TextView>(android.R.id.message)!!.text.toString()
            assertTrue(text.contains("SUB_REALITY"));assertFalse(text.contains("synthetic-token"));assertFalse(text.contains("example.invalid"))
            assertTrue(dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).hasFocus())
            assertTrue(MainBrowseFragment::class.java.getDeclaredField("updateFailureShown").apply { isAccessible=true }.getBoolean(fragment))
            dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).performClick();shadowOf(Looper.getMainLooper()).idle()
            assertFalse(dialog.isShowing)
        } finally { task?.cancel(); controller.pause().stop().destroy() }
    }

    private fun subscriptionFixture(name: String) = io.nekohasekai.sagernet.database.ProxyGroup(
        name = name, type = io.nekohasekai.sagernet.GroupType.SUBSCRIPTION,
        subscription = io.nekohasekai.sagernet.database.SubscriptionBean().apply {
            initializeDefaultValues(); link = "https://fixture.invalid/subscription"; lastUpdated = 123
            subscriptionUserinfo = "old-info"
        })
    private fun subscriptionProfile(name: String, port: Int) = io.nekohasekai.sagernet.fmt.socks.SOCKSBean().apply {
        initializeDefaultValues(); this.name = name; serverAddress = "192.168.1.22"; serverPort = port
    }
    @Test fun subscriptionCommitUpdatesProfilesAndMetadataTogetherWithoutConnecting() = kotlinx.coroutines.runBlocking {
        val db = io.nekohasekai.sagernet.database.SagerDatabase
        val group = io.nekohasekai.sagernet.database.GroupManager.createGroup(subscriptionFixture("Atomic success"))
        val selected = io.nekohasekai.sagernet.database.DataStore.selectedProxy
        val current = io.nekohasekai.sagernet.database.DataStore.currentProfile
        try {
            val old = io.nekohasekai.sagernet.database.ProfileManager.createProfile(group.id, subscriptionProfile("Keep", 1080))
            old.userOrder = 7; db.proxyDao.updateProxy(old)
            io.nekohasekai.sagernet.database.ProfileManager.createProfile(group.id, subscriptionProfile("Delete", 1081))
            val result = io.nekohasekai.sagernet.group.RawUpdater.applyProfiles(group, group.subscription!!,
                listOf(subscriptionProfile("New", 1082), subscriptionProfile("Keep", 1083)), "New group title", "new-info")
            val rows = db.proxyDao.getByGroup(group.id)
            assertEquals(listOf("New", "Keep"), rows.map { it.displayName() })
            assertEquals(listOf(1L, 2L), rows.map { it.userOrder })
            assertEquals(old.id, rows.single { it.displayName() == "Keep" }.id)
            assertEquals(1083, (rows.last().requireBean() as io.nekohasekai.sagernet.fmt.socks.SOCKSBean).serverPort)
            assertEquals("New group title", db.groupDao.getById(group.id)!!.name)
            assertEquals("new-info", db.groupDao.getById(group.id)!!.subscription!!.subscriptionUserinfo)
            assertTrue(result.group.subscription!!.lastUpdated > 123)
            assertEquals("Atomic success", group.name) // Caller state changes only in doUpdate after commit.
            assertEquals(123, group.subscription!!.lastUpdated.toInt())
            assertEquals(selected, io.nekohasekai.sagernet.database.DataStore.selectedProxy)
            assertEquals(current, io.nekohasekai.sagernet.database.DataStore.currentProfile)
        } finally { db.proxyDao.deleteByGroup(group.id); db.groupDao.deleteById(group.id) }
    }
    @Test fun subscriptionMetadataWriteFailureRollsBackInsertUpdateAndDelete() = kotlinx.coroutines.runBlocking {
        val db = io.nekohasekai.sagernet.database.SagerDatabase
        val group = io.nekohasekai.sagernet.database.GroupManager.createGroup(subscriptionFixture("Atomic rollback"))
        val sql = db.instance.openHelper.writableDatabase
        val trigger = "subscription_rollback_${group.id}"
        try {
            io.nekohasekai.sagernet.database.ProfileManager.createProfile(group.id, subscriptionProfile("Keep", 1080))
            io.nekohasekai.sagernet.database.ProfileManager.createProfile(group.id, subscriptionProfile("Delete", 1081))
            val before = db.proxyDao.getByGroup(group.id).map { it.id to io.nekohasekai.sagernet.fmt.KryoConverters.serialize(it).toList() }
            sql.execSQL("CREATE TRIGGER $trigger BEFORE UPDATE ON proxy_groups WHEN OLD.id = ${group.id} BEGIN SELECT RAISE(ABORT, 'synthetic metadata write failure'); END")
            try {
                io.nekohasekai.sagernet.group.RawUpdater.applyProfiles(group, group.subscription!!,
                    listOf(subscriptionProfile("Keep", 1090), subscriptionProfile("New", 1091)), "Must not apply", "new-info")
                fail("Injected DB failure must propagate")
            } catch (_: android.database.sqlite.SQLiteException) { }
            val after = db.proxyDao.getByGroup(group.id).map { it.id to io.nekohasekai.sagernet.fmt.KryoConverters.serialize(it).toList() }
            assertEquals(before, after)
            val stored = db.groupDao.getById(group.id)!!
            assertEquals("Atomic rollback", stored.name); assertEquals(123, stored.subscription!!.lastUpdated.toInt())
            assertEquals("old-info", stored.subscription!!.subscriptionUserinfo)
            assertEquals(123, group.subscription!!.lastUpdated.toInt())
        } finally { sql.execSQL("DROP TRIGGER IF EXISTS $trigger"); db.proxyDao.deleteByGroup(group.id); db.groupDao.deleteById(group.id) }
    }
    @Test fun emptySubscriptionNeverClearsWorkingGroup() = kotlinx.coroutines.runBlocking {
        val db = io.nekohasekai.sagernet.database.SagerDatabase
        val group = io.nekohasekai.sagernet.database.GroupManager.createGroup(subscriptionFixture("Empty rejected"))
        try {
            val old = io.nekohasekai.sagernet.database.ProfileManager.createProfile(group.id, subscriptionProfile("Keep", 1080))
            try { io.nekohasekai.sagernet.group.RawUpdater.applyProfiles(group, group.subscription!!, emptyList()); fail("Empty subscription must be rejected") }
            catch (_: IllegalArgumentException) { }
            assertEquals(listOf(old.id), db.proxyDao.getByGroup(group.id).map { it.id })
            assertEquals(123, db.groupDao.getById(group.id)!!.subscription!!.lastUpdated.toInt())
        } finally { db.proxyDao.deleteByGroup(group.id); db.groupDao.deleteById(group.id) }
    }
    @Test fun subscriptionEditedDuringDownloadCannotBeOverwrittenByOldResult() = kotlinx.coroutines.runBlocking {
        val db = io.nekohasekai.sagernet.database.SagerDatabase
        val group = io.nekohasekai.sagernet.database.GroupManager.createGroup(subscriptionFixture("Edit guard"))
        try {
            val old = io.nekohasekai.sagernet.database.ProfileManager.createProfile(group.id, subscriptionProfile("Keep", 1080))
            val edited = db.groupDao.getById(group.id)!!
            edited.subscription!!.customUserAgent = "Updated fixture agent"; db.groupDao.updateGroup(edited)
            try { io.nekohasekai.sagernet.group.RawUpdater.applyProfiles(group, group.subscription!!, listOf(subscriptionProfile("New", 1081))); fail("Stale result must be rejected") }
            catch (_: IllegalStateException) { }
            assertEquals(listOf(old.id), db.proxyDao.getByGroup(group.id).map { it.id })
            assertEquals("Updated fixture agent", db.groupDao.getById(group.id)!!.subscription!!.customUserAgent)
        } finally { db.proxyDao.deleteByGroup(group.id); db.groupDao.deleteById(group.id) }
    }

    @Test fun subscriptionJournalPersistsOnlyWhitelistedMetadataAndSupportsRemoval() {
        val journal = io.nekohasekai.sagernet.group.SubscriptionUpdateJournal
        val prefs = RuntimeEnvironment.getApplication().getSharedPreferences("subscription_update_results_v1", android.content.Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        try {
            val result = io.nekohasekai.sagernet.group.SubscriptionUpdateResult(io.nekohasekai.sagernet.group.SubscriptionUpdateOutcome.FAILURE,
                io.nekohasekai.sagernet.group.SubscriptionUpdateStage.DOWNLOAD, 1234, 50,
                category = io.nekohasekai.sagernet.group.SubscriptionFailureCategory.TLS_TIME)
            journal.write(12L, result)
            assertEquals(result, journal.read(12L))
            assertEquals(result.encode(), prefs.getString("12", null))
            val text = io.nekohasekai.sagernet.group.SubscriptionUpdatePresentation.details(RuntimeEnvironment.getApplication(), journal.read(12L))
            assertTrue(text.contains("SUB_TLS_TIME")); assertFalse(text.contains("https://")); assertFalse(text.contains("password="))
            prefs.edit().putString("12", "corrupt synthetic-token").commit()
            assertNull(journal.read(12L))
            journal.write(12L, result); journal.remove(12L); assertNull(journal.read(12L))
        } finally { prefs.edit().clear().commit() }
    }
    @Test fun subscriptionJournalIsBoundedEvenIfDeviceClockMovesBackwards() {
        val journal = io.nekohasekai.sagernet.group.SubscriptionUpdateJournal
        val prefs = RuntimeEnvironment.getApplication().getSharedPreferences("subscription_update_results_v1", android.content.Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        try {
            for (id in 1L..70L) journal.write(id, io.nekohasekai.sagernet.group.SubscriptionUpdateResult(
                io.nekohasekai.sagernet.group.SubscriptionUpdateOutcome.SUCCESS,
                io.nekohasekai.sagernet.group.SubscriptionUpdateStage.APPLY, 1000 + id, 10, 3))
            assertEquals(64, prefs.all.size)
            journal.write(999L, io.nekohasekai.sagernet.group.SubscriptionUpdateResult(
                io.nekohasekai.sagernet.group.SubscriptionUpdateOutcome.CANCELLED,
                io.nekohasekai.sagernet.group.SubscriptionUpdateStage.UPDATE, 1, 0))
            assertEquals(64, prefs.all.size); assertNotNull(journal.read(999L))
        } finally { prefs.edit().clear().commit() }
    }
    @Test fun tvSubscriptionJournalIsAvailableWithRemoteOkFocus() {
        TvUiPreferences.phoneMode = false
        val controller = Robolectric.buildActivity(MainActivityTv::class.java).setup().visible()
        val journal = io.nekohasekai.sagernet.group.SubscriptionUpdateJournal
        val id = io.nekohasekai.sagernet.database.DataStore.selectedGroup.takeIf { it > 0 } ?: 987654L
        val old = io.nekohasekai.sagernet.database.DataStore.selectedGroup
        try {
            io.nekohasekai.sagernet.database.DataStore.selectedGroup = id
            journal.write(id, io.nekohasekai.sagernet.group.SubscriptionUpdateResult(
                io.nekohasekai.sagernet.group.SubscriptionUpdateOutcome.FAILURE,
                io.nekohasekai.sagernet.group.SubscriptionUpdateStage.APPLY, 1234, 50,
                category = io.nekohasekai.sagernet.group.SubscriptionFailureCategory.LOCAL_SAVE))
            controller.get().supportFragmentManager.executePendingTransactions(); shadowOf(Looper.getMainLooper()).idle()
            val fragment = controller.get().supportFragmentManager.findFragmentById(R.id.tv_container) as MainBrowseFragment
            MainBrowseFragment::class.java.getDeclaredMethod("handleAction", java.lang.Long.TYPE).apply { isAccessible = true }.invoke(fragment, 15L)
            val dialog = org.robolectric.shadows.ShadowDialog.getLatestDialog() as android.app.AlertDialog
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(dialog.isShowing); assertTrue(dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).hasFocus())
            assertTrue(dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).isFocusableInTouchMode)
            val text = dialog.findViewById<android.widget.TextView>(android.R.id.message)!!.text.toString()
            assertTrue(text.contains("SUB_LOCAL_SAVE")); assertFalse(text.contains("https://"))
            dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).performClick()
            shadowOf(Looper.getMainLooper()).idle(); assertFalse(dialog.isShowing)
        } finally { journal.remove(id); io.nekohasekai.sagernet.database.DataStore.selectedGroup = old; controller.pause().stop().destroy() }
    }

    @Test fun emptyJsonSubscriptionIsParseFailureNotLocalStorageFailure() = kotlinx.coroutines.runBlocking {
        for (text in listOf("", "  ", "[]", "{\"outbounds\":[]}")) {
            try { io.nekohasekai.sagernet.group.RawUpdater.parseSubscriptionContent(text); fail("Empty response must not reach apply") }
            catch (failure: io.nekohasekai.sagernet.group.SubscriptionUpdateFailure) {
                assertEquals(io.nekohasekai.sagernet.group.SubscriptionUpdateStage.PARSE, failure.stage)
                assertEquals(io.nekohasekai.sagernet.group.SubscriptionFailureCategory.EMPTY, failure.category)
            }
        }
    }
    @Test fun subscriptionJsonParsesOfflineWithoutClaimingRuntimeCompatibility() = kotlinx.coroutines.runBlocking {
        val parsed = io.nekohasekai.sagernet.group.RawUpdater.parseSubscriptionContent(
            "{\"outbounds\":[{\"type\":\"direct\"},{\"type\":\"socks\",\"tag\":\"Fixture\",\"server\":\"192.168.1.22\",\"server_port\":10808}]}")
        assertEquals(1, parsed.size)
        assertTrue(parsed.single() is moe.matsuri.nb4a.proxy.config.ConfigBean)
        assertEquals("Fixture", parsed.single().name)
    }

    @Test fun subscriptionSummaryShareIsExplicitTextOnlyAndContainsNoProviderData() {
        val app = RuntimeEnvironment.getApplication()
        val record = io.nekohasekai.sagernet.group.SubscriptionUpdateResult(
            io.nekohasekai.sagernet.group.SubscriptionUpdateOutcome.FAILURE,
            io.nekohasekai.sagernet.group.SubscriptionUpdateStage.DOWNLOAD, 1234, 50,
            category = io.nekohasekai.sagernet.group.SubscriptionFailureCategory.TLS_TIME)
        val report = io.nekohasekai.sagernet.group.SubscriptionUpdatePresentation.report(app, record)
        assertTrue(report.contains("SUB_TLS_TIME")); assertTrue(report.contains("Android API:"))
        for (secret in listOf("https://", "password=", "synthetic-token", "private_key", "uuid=")) assertFalse(report.contains(secret))
        io.nekohasekai.sagernet.group.SubscriptionUpdatePresentation.share(app, record)
        val chooser = shadowOf(app).nextStartedActivity
        assertEquals(Intent.ACTION_CHOOSER, chooser.action)
        @Suppress("DEPRECATION") val target = chooser.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)!!
        assertEquals(Intent.ACTION_SEND, target.action); assertEquals("text/plain", target.type)
        assertEquals(report, target.getStringExtra(Intent.EXTRA_TEXT))
        assertNull(target.data); assertFalse(target.hasExtra(Intent.EXTRA_STREAM))
    }

    private fun localSubscriptionFile(): Pair<java.io.File, String> {
        val app = RuntimeEnvironment.getApplication()
        val authority = "${app.packageName}.cache"
        val info = app.packageManager.resolveContentProvider(authority, android.content.pm.PackageManager.GET_META_DATA)!!
        assertTrue(info.grantUriPermissions); assertFalse(info.exported)
        val provider = androidx.core.content.FileProvider()
        provider.attachInfo(app, info)
        org.robolectric.shadows.ShadowContentResolver.registerProviderInternal(authority, provider)
        val file = java.io.File(app.cacheDir, "subscription-fixture-${System.nanoTime()}.json")
        file.writeText("{\"outbounds\":[{\"type\":\"socks\",\"tag\":\"Offline fixture\",\"server\":\"192.168.1.22\",\"server_port\":10808}]}")
        return file to androidx.core.content.FileProvider.getUriForFile(app, authority, file).toString()
    }
    private fun subscriptionCallback(success: suspend (io.nekohasekai.sagernet.database.ProxyGroup) -> Unit) =
        object : io.nekohasekai.sagernet.database.GroupManager.Interface {
            override suspend fun confirm(message: String) = true
            override suspend fun alert(message: String) { }
            override suspend fun onUpdateSuccess(group: io.nekohasekai.sagernet.database.ProxyGroup, changed: Int,
                added: List<String>, updated: Map<String, String>, deleted: List<String>, duplicate: List<String>, byUser: Boolean) { success(group) }
            override suspend fun onUpdateFailure(group: io.nekohasekai.sagernet.database.ProxyGroup, message: String) { fail("Offline update failed: $message") }
        }
    @Test fun subscriptionLockIsHeldThroughSuccessCallbackAndUiFailureDoesNotUndoCommit() = kotlinx.coroutines.runBlocking {
        val (file, uri) = localSubscriptionFile()
        val db = io.nekohasekai.sagernet.database.SagerDatabase
        val group = io.nekohasekai.sagernet.database.GroupManager.createGroup(subscriptionFixture("Full local update").apply { subscription!!.link = uri })
        var visited = false
        try {
            val callback = subscriptionCallback { applied ->
                visited = true
                assertTrue(applied.id in io.nekohasekai.sagernet.group.GroupUpdater.updating)
                assertFalse(io.nekohasekai.sagernet.group.GroupUpdater.executeUpdate(applied, false, null))
                throw IllegalStateException("Synthetic UI unavailable after commit")
            }
            assertTrue(io.nekohasekai.sagernet.group.GroupUpdater.executeUpdate(group, false, callback))
            assertTrue(visited); assertFalse(group.id in io.nekohasekai.sagernet.group.GroupUpdater.updating)
            assertEquals(1, db.proxyDao.getByGroup(group.id).size)
            assertEquals(io.nekohasekai.sagernet.group.SubscriptionUpdateOutcome.SUCCESS,
                io.nekohasekai.sagernet.group.SubscriptionUpdateJournal.read(group.id)!!.outcome)
            assertTrue(db.groupDao.getById(group.id)!!.subscription!!.lastUpdated > 123)
        } finally {
            io.nekohasekai.sagernet.group.SubscriptionUpdateJournal.remove(group.id)
            db.proxyDao.deleteByGroup(group.id); db.groupDao.deleteById(group.id); file.delete()
        }
    }
    @Test fun cancellationAfterCommittedSubscriptionPreservesSuccessfulResultAndReleasesLock() = kotlinx.coroutines.runBlocking {
        val (file, uri) = localSubscriptionFile()
        val db = io.nekohasekai.sagernet.database.SagerDatabase
        val group = io.nekohasekai.sagernet.database.GroupManager.createGroup(subscriptionFixture("Post-commit cancel").apply { subscription!!.link = uri })
        try {
            val callback = subscriptionCallback { throw kotlinx.coroutines.CancellationException("Synthetic post-commit cancel") }
            try { io.nekohasekai.sagernet.group.GroupUpdater.executeUpdate(group, false, callback); fail("Cancellation must propagate") }
            catch (_: kotlinx.coroutines.CancellationException) { }
            assertFalse(group.id in io.nekohasekai.sagernet.group.GroupUpdater.updating)
            assertEquals(1, db.proxyDao.getByGroup(group.id).size)
            assertEquals(io.nekohasekai.sagernet.group.SubscriptionUpdateOutcome.SUCCESS,
                io.nekohasekai.sagernet.group.SubscriptionUpdateJournal.read(group.id)!!.outcome)
        } finally {
            io.nekohasekai.sagernet.group.SubscriptionUpdateJournal.remove(group.id)
            db.proxyDao.deleteByGroup(group.id); db.groupDao.deleteById(group.id); file.delete()
        }
    }
    @Test fun serviceReportWithoutCoreIsStructuredAndNeverFallsBackDirect() {
        val binder = io.nekohasekai.sagernet.bg.BaseService.Binder()
        val result = io.nekohasekai.sagernet.group.ConnectionTestResult.decode(binder.testConnectionReport())!!
        assertFalse(result.available)
        assertEquals(io.nekohasekai.sagernet.group.SubscriptionFailureCategory.CORE, result.category)
        binder.close()
    }
    @Test fun connectionFailureDialogIsPersistentSafeAndCloseFocused() {
        val controller = Robolectric.buildActivity(MainActivity::class.java, Intent(Intent.ACTION_MAIN)).setup().visible()
        try {
            if (isPreview) org.robolectric.shadows.ShadowDialog.getLatestDialog()?.dismiss()
            val result = io.nekohasekai.sagernet.group.ConnectionTestResult(1,1234,-1,
                io.nekohasekai.sagernet.group.SubscriptionFailureCategory.CLOSED)
            val dialog = io.nekohasekai.sagernet.group.ConnectionTestPresentation.show(controller.get(),result)
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(dialog.isShowing); assertTrue(dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).hasFocus())
            val message = dialog.findViewById<android.widget.TextView>(android.R.id.message)!!.text.toString()
            assertTrue(message.contains("NET_CLOSED")); assertFalse(message.contains("https://"))
            io.nekohasekai.sagernet.group.ConnectionTestPresentation.save(result)
            assertEquals(result,io.nekohasekai.sagernet.group.ConnectionTestPresentation.read(1))
            assertNull(io.nekohasekai.sagernet.group.ConnectionTestPresentation.read(2))
            dialog.dismiss()
        } finally { controller.pause().stop().destroy() }
    }
    @Test fun managedGatewayRefreshKeepsIdCredentialsAndDoesNotSwitchVpn() = kotlinx.coroutines.runBlocking {
        val db = io.nekohasekai.sagernet.database.SagerDatabase
        val group = io.nekohasekai.sagernet.database.GroupManager.createGroup(io.nekohasekai.sagernet.database.ProxyGroup(name="Gateway managed fixture"))
        val oldState = io.nekohasekai.sagernet.database.DataStore.serviceState
        val selected = io.nekohasekai.sagernet.database.DataStore.selectedProxy
        val active = io.nekohasekai.sagernet.database.DataStore.currentProfile
        try {
            io.nekohasekai.sagernet.database.DataStore.serviceState = io.nekohasekai.sagernet.bg.BaseService.State.Stopped
            val first = io.nekohasekai.sagernet.ui.lan.GatewayProfileStore.save(io.nekohasekai.sagernet.ui.lan.ProxyCandidate("192.168.2.1",10808,
                io.nekohasekai.sagernet.ui.lan.ProbeKind.TCP_UNVERIFIED),false,group.id,"My gateway","synthetic-user","synthetic-pass")
            val next = io.nekohasekai.sagernet.ui.lan.GatewayProfileStore.save(io.nekohasekai.sagernet.ui.lan.ProxyCandidate("192.168.3.1",10808,
                io.nekohasekai.sagernet.ui.lan.ProbeKind.TCP_UNVERIFIED),false,group.id,"Ignored rename","","",)
            assertTrue(first.created);assertFalse(next.created);assertEquals(first.profile.id,next.profile.id)
            val bean = db.proxyDao.getById(next.profile.id)!!.requireBean() as io.nekohasekai.sagernet.fmt.socks.SOCKSBean
            assertEquals("192.168.3.1",bean.serverAddress);assertEquals("My gateway",bean.name)
            assertEquals("synthetic-user",bean.username);assertEquals("synthetic-pass",bean.password)
            assertEquals(selected,io.nekohasekai.sagernet.database.DataStore.selectedProxy)
            assertEquals(active,io.nekohasekai.sagernet.database.DataStore.currentProfile)
            io.nekohasekai.sagernet.database.DataStore.currentProfile = next.profile.id
            io.nekohasekai.sagernet.database.DataStore.serviceState = io.nekohasekai.sagernet.bg.BaseService.State.Connected
            try {
                io.nekohasekai.sagernet.ui.lan.GatewayProfileStore.save(io.nekohasekai.sagernet.ui.lan.ProxyCandidate("192.168.4.1",10808,
                    io.nekohasekai.sagernet.ui.lan.ProbeKind.TCP_UNVERIFIED),false,group.id,"Fixture","","")
                fail("Active profile must not be rewritten")
            } catch (_: IllegalStateException) { }
            assertEquals("192.168.3.1",db.proxyDao.getById(next.profile.id)!!.requireBean().serverAddress)
        } finally {
            io.nekohasekai.sagernet.database.DataStore.serviceState=oldState
            io.nekohasekai.sagernet.database.DataStore.currentProfile=active
            db.proxyDao.deleteByGroup(group.id);db.groupDao.deleteById(group.id)
        }
    }
    @Test fun gatewayActionDoesNotAdoptManualProfiles() = kotlinx.coroutines.runBlocking {
        val db = io.nekohasekai.sagernet.database.SagerDatabase
        val group = io.nekohasekai.sagernet.database.GroupManager.createGroup(io.nekohasekai.sagernet.database.ProxyGroup(name="Gateway manual fixture"))
        try {
            val candidate = io.nekohasekai.sagernet.ui.lan.ProxyCandidate("192.168.2.1",10808,io.nekohasekai.sagernet.ui.lan.ProbeKind.TCP_UNVERIFIED)
            val manual = io.nekohasekai.sagernet.ui.lan.LanProfileStore.save(candidate,false,group.id,"Manual","","",true)
            val first = io.nekohasekai.sagernet.ui.lan.GatewayProfileStore.save(candidate,false,group.id,"Gateway","","")
            assertFalse(first.created); assertEquals(manual.profile.id,first.profile.id)
            val next = io.nekohasekai.sagernet.ui.lan.GatewayProfileStore.save(candidate.copy(host="192.168.3.1"),false,group.id,"Gateway","","")
            assertTrue(next.created);assertNotEquals(manual.profile.id,next.profile.id)
            assertEquals("192.168.2.1",db.proxyDao.getById(manual.profile.id)!!.requireBean().serverAddress)
        } finally { db.proxyDao.deleteByGroup(group.id);db.groupDao.deleteById(group.id) }
    }
    @Test fun quickGatewayScreenDoesNotStartScannerOrConnect() {
        val controller = Robolectric.buildActivity(MainActivity::class.java,
            Intent(RuntimeEnvironment.getApplication(),MainActivity::class.java).putExtra("tv_tools",true)
                .putExtra("tv_destination",R.id.nav_lan_discovery).putExtra("gateway_quick",true)).setup().visible()
        try {
            controller.get().supportFragmentManager.executePendingTransactions();shadowOf(Looper.getMainLooper()).idle()
            assertEquals(android.view.View.VISIBLE,controller.get().findViewById<android.view.View>(R.id.lan_gateway_action).visibility)
            assertEquals(android.view.View.GONE,controller.get().findViewById<android.view.View>(R.id.lan_scan).visibility)
            assertEquals(android.view.View.GONE,controller.get().findViewById<android.view.View>(R.id.lan_ports).visibility)
            assertFalse(controller.get().intent.hasExtra("gateway_quick"))
        } finally { controller.pause().stop().destroy() }
    }
    @Test fun topRowUpdateTileAtEndOffersReadyUpdateDialog() {
        TvUiPreferences.phoneMode = false
        val app = RuntimeEnvironment.getApplication()
        val cacheApk = java.io.File(java.io.File(app.cacheDir, "updates"), "TunXBox-ready-fixture.apk").apply {
            parentFile?.mkdirs()
            writeText("fixture-apk")
        }
        val stateFile = java.io.File(app.filesDir, "app_update_auto_state_v1.json")
        val nextCode = io.nekohasekai.sagernet.BuildConfig.VERSION_CODE.toLong() + 1L
        val snapshot = io.nekohasekai.sagernet.ui.update.AutoUpdateSnapshot(
            phase = io.nekohasekai.sagernet.ui.update.AutoUpdatePhase.READY,
            channel = io.nekohasekai.sagernet.ui.update.UpdateChannel.TEST,
            checkedAtMs = System.currentTimeMillis(),
            version = "1.7.0-rc.999",
            versionCode = nextCode,
            apkName = cacheApk.name,
            apkUrl = "https://github.com/LeonidYasin/TunXBox/releases/download/v1.7.0-rc/${cacheApk.name}",
            apkSize = 123456L,
            commit = "a".repeat(40),
            abis = setOf("arm64-v8a"),
            sha256 = "b".repeat(64),
            downloadedBytes = 123456L,
            totalBytes = 123456L,
            readyFilePath = cacheApk.absolutePath,
        )
        stateFile.writeText(snapshot.toJson().toString())
        val controller = Robolectric.buildActivity(MainActivityTv::class.java).setup().visible()
        try {
            controller.get().supportFragmentManager.executePendingTransactions()
            shadowOf(Looper.getMainLooper()).idle()
            val fragment = controller.get().supportFragmentManager.findFragmentById(R.id.tv_container) as MainBrowseFragment
            val row = fragment.adapter[0] as androidx.leanback.widget.ListRow
            val last = row.adapter[row.adapter.size() - 1] as io.nekohasekai.sagernet.ui.tv.TvAction
            assertEquals(17L, last.id)
            assertTrue(last.highlighted)
            assertTrue(last.title.contains("1.7.0-rc.999"))
            fragment.javaClass.getDeclaredMethod("handleAction", Long::class.javaPrimitiveType).apply { isAccessible = true }.invoke(fragment, 17L)
            shadowOf(Looper.getMainLooper()).idle()
            val dialog = org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog()
            assertTrue(dialog.isShowing)
            assertEquals(
                controller.get().getString(R.string.tv_update_install_now),
                dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).text.toString(),
            )
            assertNull(shadowOf(controller.get()).nextStartedActivity)
        } finally {
            controller.pause().stop().destroy()
            cacheApk.delete()
            stateFile.delete()
        }
    }

    @Test
    fun `config builder wires ByeDPI detour for TCP VPN profiles and standalone SOCKS profiles`() {
        kotlinx.coroutines.runBlocking {
            val group = io.nekohasekai.sagernet.database.GroupManager.createGroup(
                io.nekohasekai.sagernet.database.ProxyGroup().apply { name = "ByeDpiTest" },
            )
            val tcpBean = io.nekohasekai.sagernet.fmt.v2ray.VMessBean().apply {
                name = "VmessNode"
                serverAddress = "vpn.example.org"
                serverPort = 443
                uuid = "11111111-1111-1111-1111-111111111111"
            }
            val tcpEntity = io.nekohasekai.sagernet.database.ProfileManager.createProfile(group.id, tcpBean)

            val directConfig = io.nekohasekai.sagernet.fmt.buildConfig(
                tcpEntity,
                forTest = true,
                byeDpiOverridePresetId = io.nekohasekai.sagernet.byedpi.ByeDpiPresets.MODE_OFF,
            )
            assertTrue(directConfig.byeDpiServices.isEmpty())

            val tunedConfig = io.nekohasekai.sagernet.fmt.buildConfig(
                tcpEntity,
                forTest = true,
                byeDpiOverridePresetId = "oob_disorder",
            )
            assertEquals(1, tunedConfig.byeDpiServices.size)
            val spec = tunedConfig.byeDpiServices.single()
            assertEquals("oob_disorder", spec.presetId)
            val outbounds = org.json.JSONObject(tunedConfig.config).getJSONArray("outbounds")
            assertEquals(io.nekohasekai.sagernet.fmt.TAG_PROXY, outbounds.getJSONObject(0).optString("tag"))
            var proxyDetour: String? = null
            var hasByeDpiSocks = false
            for (i in 0 until outbounds.length()) {
                val ob = outbounds.getJSONObject(i)
                if (ob.optString("tag") == io.nekohasekai.sagernet.fmt.TAG_PROXY) {
                    proxyDetour = ob.optString("detour", "")
                }
                if (ob.optString("type") == "socks" && ob.optInt("server_port") == spec.port) {
                    hasByeDpiSocks = ob.optString("tag").startsWith("byedpi-oob_disorder-")
                }
            }
            assertTrue(hasByeDpiSocks)
            assertTrue(proxyDetour!!.startsWith("byedpi-oob_disorder-"))

            val standaloneBean = io.nekohasekai.sagernet.fmt.socks.SOCKSBean().apply {
                name = "StandaloneByeDpi"
                serverAddress = io.nekohasekai.sagernet.byedpi.ByeDpiPresets.STANDALONE_HOST
                serverPort = io.nekohasekai.sagernet.byedpi.ByeDpiPresets.STANDALONE_PORT
            }
            val standaloneEntity = io.nekohasekai.sagernet.database.ProfileManager.createProfile(group.id, standaloneBean)
            val standaloneConfig = io.nekohasekai.sagernet.fmt.buildConfig(standaloneEntity, forTest = true)
            assertEquals(1, standaloneConfig.byeDpiServices.size)
            val standaloneRoot = org.json.JSONObject(standaloneConfig.config)
            val standaloneProxy = standaloneRoot.getJSONArray("outbounds").getJSONObject(0)
            assertEquals(io.nekohasekai.sagernet.fmt.TAG_PROXY, standaloneProxy.optString("tag"))
            assertEquals("dns-direct", standaloneProxy.optJSONObject("domain_resolver")?.optString("server"))
            assertFalse(standaloneRoot.getJSONObject("route").optBoolean("auto_detect_interface", true))

            val xhttpExtraBean = io.nekohasekai.sagernet.fmt.v2ray.VMessBean().apply {
                alterId = -1
                parseDuckSoft(
                    "https://11111111-1111-1111-1111-111111111111@example.com:443?type=xhttp&security=reality&path=%2Fxhttp&extra=%7B%22mode%22%3A%22stream-one%22%7D#XhttpExtra".toHttpUrl(),
                )
            }
            assertEquals("xhttp", xhttpExtraBean.type)
            assertEquals("/xhttp", xhttpExtraBean.path)
            assertEquals("stream-one", xhttpExtraBean.earlyDataHeaderName)
        }
    }

    @Test
    fun `tv overlay settings and permission dialogs work under Theme Leanback without AppCompat crash`() {
        io.nekohasekai.sagernet.ui.tv.TvOverlayPreferences.mode =
            io.nekohasekai.sagernet.ui.tv.TvOverlayMode.OFF
        val controller = Robolectric.buildActivity(MainActivityTv::class.java).setup().visible()
        try {
            val activity = controller.get()
            activity.supportFragmentManager.executePendingTransactions()
            shadowOf(Looper.getMainLooper()).idle()
            val fragment = activity.supportFragmentManager.findFragmentById(R.id.tv_container) as MainBrowseFragment

            // 1. Clicking TV_OVERLAY (21L) on Leanback TV theme must open framework AlertDialog, not crash AppCompat.
            fragment.javaClass.getDeclaredMethod("handleAction", Long::class.javaPrimitiveType)
                .apply { isAccessible = true }
                .invoke(fragment, 21L)
            shadowOf(Looper.getMainLooper()).idle()

            val settingsDialog = org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog()
            assertTrue(settingsDialog.isShowing)
            assertEquals(
                activity.getString(
                    R.string.tv_overlay_dialog_title,
                    activity.getString(R.string.tv_overlay_short_off),
                    activity.getString(R.string.tv_overlay_perm_missing_short),
                ),
                shadowOf(settingsDialog).title.toString(),
            )

            // 2. Selecting "ALL" (index 0) updates preference, shows permission recommendation AlertDialog cleanly,
            // and pressing positive button when TV firmware hides overlay settings opens fallback dialog cleanly.
            shadowOf(settingsDialog).clickOnItem(0)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(
                io.nekohasekai.sagernet.ui.tv.TvOverlayMode.ALL,
                io.nekohasekai.sagernet.ui.tv.TvOverlayPreferences.mode,
            )

            val permDialog = org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog()
            assertTrue(permDialog.isShowing)
            assertEquals(
                activity.getString(R.string.tv_overlay_perm_needed_title),
                shadowOf(permDialog).title.toString(),
            )

            permDialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).performClick()
            shadowOf(Looper.getMainLooper()).idle()
            val unavailableDialog = org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog()
            assertTrue(unavailableDialog.isShowing)
            assertEquals(
                activity.getString(R.string.tv_overlay_perm_unavailable_tv, activity.packageName),
                shadowOf(unavailableDialog).message.toString(),
            )

            // 3. Triggering test banner & service alerts falls back to Toast safely without crashing.
            io.nekohasekai.sagernet.ui.tv.TvStatusOverlayManager.showTestOverlay(activity)
            io.nekohasekai.sagernet.ui.tv.TvStatusOverlayManager.notifyConnected(activity, "Iceland", afterFailover = false)
            io.nekohasekai.sagernet.ui.tv.TvStatusOverlayManager.notifyCoreError(activity, "Iceland", "test")
            shadowOf(Looper.getMainLooper()).idle()
            assertNotNull(org.robolectric.shadows.ShadowToast.getLatestToast())
        } finally {
            io.nekohasekai.sagernet.ui.tv.TvOverlayPreferences.mode =
                io.nekohasekai.sagernet.ui.tv.TvOverlayMode.OFF
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun `byedpi dialog works under Theme Leanback and standalone config avoids fakeip loop`() {
        kotlinx.coroutines.runBlocking {
            val group = io.nekohasekai.sagernet.database.GroupManager.createGroup(
                io.nekohasekai.sagernet.database.ProxyGroup().apply { name = "ByeDpiUiTest" },
            )
            val vlessBean = io.nekohasekai.sagernet.fmt.v2ray.VMessBean().apply {
                alterId = -1
                name = "VlessNode"
                serverAddress = "vpn.example.org"
                serverPort = 443
                uuid = "11111111-1111-1111-1111-111111111111"
                security = "tls"
                realityPubKey = "pub"
            }
            val entity = io.nekohasekai.sagernet.database.ProfileManager.createProfile(group.id, vlessBean)
            io.nekohasekai.sagernet.byedpi.ByeDpiProfileStore.setMode(entity.id, "tls_split")

            val vpnWithByeDpi = io.nekohasekai.sagernet.fmt.buildConfig(entity, forTest = false)
            val vpnJson = org.json.JSONObject(vpnWithByeDpi.config)
            val outbounds = vpnJson.getJSONArray("outbounds")
            var foundDomainResolver = false
            for (i in 0 until outbounds.length()) {
                val ob = outbounds.getJSONObject(i)
                if (ob.optString("tag") == io.nekohasekai.sagernet.fmt.TAG_PROXY) {
                    foundDomainResolver = ob.optJSONObject("domain_resolver")?.optString("server") == "dns-direct"
                }
            }
            assertTrue("ByeDPI detour outbound must resolve server via dns-direct", foundDomainResolver)

            val standalone = io.nekohasekai.sagernet.byedpi.ByeDpiProfileStore.ensureStandaloneProfile(group.id)
            io.nekohasekai.sagernet.database.DataStore.enableFakeDns = true
            val standaloneCfg = io.nekohasekai.sagernet.fmt.buildConfig(standalone, forTest = false)
            val standaloneJson = org.json.JSONObject(standaloneCfg.config)
            assertFalse("Standalone ByeDPI must disable FakeIP", standaloneJson.getJSONObject("dns").has("fakeip"))
            assertEquals("dns-direct", standaloneJson.getJSONObject("dns").optString("final"))
            val rules = standaloneJson.getJSONObject("route").getJSONArray("rules")
            assertTrue((0 until rules.length()).any { idx ->
                val r = rules.getJSONObject(idx)
                r.optString("action") == "resolve" && r.optString("server") == "dns-direct"
            })

            val controller = Robolectric.buildActivity(MainActivityTv::class.java).setup().visible()
            try {
                val activity = controller.get()
                activity.supportFragmentManager.executePendingTransactions()
                shadowOf(Looper.getMainLooper()).idle()
                io.nekohasekai.sagernet.byedpi.ByeDpiUiHelper.openProfileByeDpiDialog(
                    activity = activity,
                    entity = entity,
                    isActiveProfile = false,
                ) {}
                shadowOf(Looper.getMainLooper()).idle()
                val dialog = org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog()
                assertTrue(dialog.isShowing)
            } finally {
                controller.pause().stop().destroy()
            }
        }
    }

    @Test
    fun `config builder applies RU Protection anti-leak shields, local DNS, FakeDNS off, and direct RU routing`() {
        kotlinx.coroutines.runBlocking {
            val group = io.nekohasekai.sagernet.database.GroupManager.createGroup(
                io.nekohasekai.sagernet.database.ProxyGroup(name = "RU Protection group"),
            )
            val bean = io.nekohasekai.sagernet.fmt.socks.SOCKSBean().apply {
                initializeDefaultValues()
                serverAddress = "198.51.100.10"
                serverPort = 1080
                name = "RU test node"
            }
            val entity = io.nekohasekai.sagernet.database.ProfileManager.createProfile(group.id, bean)
            val prevRu = io.nekohasekai.sagernet.database.DataStore.ruProtection
            val prevFake = io.nekohasekai.sagernet.database.DataStore.enableFakeDns
            val prevAllowAccess = io.nekohasekai.sagernet.database.DataStore.allowAccess
            val prevAppendHttp = io.nekohasekai.sagernet.database.DataStore.appendHttpProxy
            try {
                io.nekohasekai.sagernet.database.DataStore.ruProtection = true
                io.nekohasekai.sagernet.database.DataStore.enableFakeDns = true
                io.nekohasekai.sagernet.database.DataStore.allowAccess = false
                io.nekohasekai.sagernet.database.DataStore.appendHttpProxy = false

                val built = io.nekohasekai.sagernet.fmt.buildConfig(entity, forTest = false)
                val json = org.json.JSONObject(built.config)
                val dns = json.getJSONObject("dns")
                assertFalse("RU Protection must disable FakeDNS", dns.has("fakeip"))
                assertEquals("dns-remote", dns.optString("final"))
                assertEquals(
                    "RU Protection must lock top-level dns.strategy to ipv4_only so AAAA queries drop cleanly",
                    "ipv4_only",
                    dns.optString("strategy"),
                )

                val servers = dns.getJSONArray("servers")
                var directServerType: String? = null
                var remoteServer: org.json.JSONObject? = null
                for (i in 0 until servers.length()) {
                    val s = servers.getJSONObject(i)
                    when (s.optString("tag")) {
                        "dns-direct" -> directServerType = s.optString("address")
                        "dns-remote" -> remoteServer = s
                    }
                }
                assertEquals("local", directServerType)
                assertNotNull("dns-remote must be present", remoteServer)
                assertEquals("https://8.8.8.8/dns-query", remoteServer!!.optString("address"))
                assertEquals("proxy", remoteServer.optString("detour"))
                assertFalse("IP-literal dns-remote must not depend on local address_resolver", remoteServer.has("address_resolver"))

                val inbounds = json.getJSONArray("inbounds")
                val inboundTags = (0 until inbounds.length()).map { inbounds.getJSONObject(it).optString("tag") }
                assertFalse("Unused mixed inbound must be hidden under RU Protection", "mixed-in" in inboundTags)

                val route = json.getJSONObject("route")
                assertTrue("Monitor/protection must enable find_process", route.optBoolean("find_process", false))
                val outbounds = json.getJSONArray("outbounds")
                assertTrue((0 until outbounds.length()).any {
                    val ob = outbounds.getJSONObject(it)
                    ob.optString("tag") == io.nekohasekai.sagernet.fmt.TAG_PROXY &&
                        ob.optJSONObject("domain_resolver")?.optString("server") == "dns-direct"
                })
                assertTrue((0 until outbounds.length()).any {
                    val ob = outbounds.getJSONObject(it)
                    ob.optString("tag") == io.nekohasekai.sagernet.fmt.TAG_BLOCK && ob.optString("type") == "block"
                })
                val rules = route.getJSONArray("rules")
                val ruleList = (0 until rules.length()).map { rules.getJSONObject(it) }
                assertTrue("Must block STUN protocol via block outbound", ruleList.any {
                    it.optString("outbound") == io.nekohasekai.sagernet.fmt.TAG_BLOCK &&
                        it.optJSONArray("protocol")?.toString()?.contains("stun") == true
                })
                assertFalse("Must not block browser DoH inside encrypted proxy tunnel so Chrome Secure DNS never stalls", ruleList.any {
                    val domains = it.optJSONArray("domain")?.toString().orEmpty()
                    it.optString("outbound") == io.nekohasekai.sagernet.fmt.TAG_BLOCK &&
                        domains.contains("chrome.cloudflare-dns.com")
                })
                assertTrue("Must actively reject IPv6 in tun-in (action=reject) instead of UDP blackholing", ruleList.any {
                    it.optJSONArray("inbound")?.toString()?.contains("tun-in") == true &&
                        it.optInt("ip_version", 0) == 6 &&
                        it.optString("action") == "reject"
                })
                assertTrue("Must route .ru / geosite:category-ru via bypass", ruleList.any {
                    it.optString("outbound") == io.nekohasekai.sagernet.fmt.TAG_BYPASS &&
                        it.optJSONArray("domain_suffix")?.toString()?.contains(".ru") == true &&
                        it.optJSONArray("rule_set")?.toString()?.contains("geosite:category-ru") == true
                })
                assertTrue("Must route geoip:ru via bypass", ruleList.any {
                    it.optString("outbound") == io.nekohasekai.sagernet.fmt.TAG_BYPASS &&
                        it.optJSONArray("rule_set")?.toString()?.contains("geoip:ru") == true
                })
                val ruleSets = route.getJSONArray("rule_set")
                val tags = (0 until ruleSets.length()).map { ruleSets.getJSONObject(it).optString("tag") }
                assertTrue("geosite:category-ru" in tags && "geoip:ru" in tags)
            } finally {
                io.nekohasekai.sagernet.database.DataStore.ruProtection = prevRu
                io.nekohasekai.sagernet.database.DataStore.enableFakeDns = prevFake
                io.nekohasekai.sagernet.database.DataStore.allowAccess = prevAllowAccess
                io.nekohasekai.sagernet.database.DataStore.appendHttpProxy = prevAppendHttp
            }
        }
    }

    @Test
    fun `config builder chains Global Exit VPS on top of any profile and avoids self-loop`() {
        kotlinx.coroutines.runBlocking {
            val group = io.nekohasekai.sagernet.database.GroupManager.createGroup(
                io.nekohasekai.sagernet.database.ProxyGroup(name = "Exit VPS group"),
            )
            val hopBean = io.nekohasekai.sagernet.fmt.socks.SOCKSBean().apply {
                initializeDefaultValues()
                serverAddress = "198.51.100.20"
                serverPort = 1080
                name = "Subscription Node"
            }
            val vpsBean = io.nekohasekai.sagernet.fmt.socks.SOCKSBean().apply {
                initializeDefaultValues()
                serverAddress = "203.0.113.55"
                serverPort = 2080
                name = "Static IP VPS"
            }
            val hopEntity = io.nekohasekai.sagernet.database.ProfileManager.createProfile(group.id, hopBean)
            val vpsEntity = io.nekohasekai.sagernet.database.ProfileManager.createProfile(group.id, vpsBean)

            val prevExitEnabled = io.nekohasekai.sagernet.database.DataStore.globalExitProxyEnabled
            val prevExitId = io.nekohasekai.sagernet.database.DataStore.globalExitProxy
            try {
                io.nekohasekai.sagernet.database.DataStore.globalExitProxy = vpsEntity.id
                io.nekohasekai.sagernet.database.DataStore.globalExitProxyEnabled = true

                // Testing/connecting normal profile chains: Device -> Subscription Node -> Static IP VPS
                val chained = io.nekohasekai.sagernet.fmt.buildConfig(hopEntity, forTest = true)
                val chainedJson = org.json.JSONObject(chained.config)
                val outbounds = chainedJson.getJSONArray("outbounds")
                var exitOutbound: org.json.JSONObject? = null
                for (i in 0 until outbounds.length()) {
                    val ob = outbounds.getJSONObject(i)
                    if (ob.optString("tag") == io.nekohasekai.sagernet.fmt.TAG_PROXY) {
                        exitOutbound = ob
                    }
                }
                assertNotNull(exitOutbound)
                assertEquals("203.0.113.55", exitOutbound!!.optString("server"))
                assertEquals("g-${hopEntity.id}", exitOutbound.optString("detour"))

                // Direct testing/connecting the VPS profile itself must NOT create a self-loop detour
                val selfTest = io.nekohasekai.sagernet.fmt.buildConfig(vpsEntity, forTest = true)
                val selfJson = org.json.JSONObject(selfTest.config)
                val selfOuts = selfJson.getJSONArray("outbounds")
                var selfProxyOb: org.json.JSONObject? = null
                for (i in 0 until selfOuts.length()) {
                    val ob = selfOuts.getJSONObject(i)
                    if (ob.optString("tag") == io.nekohasekai.sagernet.fmt.TAG_PROXY) {
                        selfProxyOb = ob
                    }
                }
                assertNotNull(selfProxyOb)
                assertEquals("203.0.113.55", selfProxyOb!!.optString("server"))
                assertFalse("VPS self-check must not detour to itself", selfProxyOb.has("detour"))
            } finally {
                io.nekohasekai.sagernet.database.DataStore.globalExitProxyEnabled = prevExitEnabled
                io.nekohasekai.sagernet.database.DataStore.globalExitProxy = prevExitId
            }
        }
    }

}
