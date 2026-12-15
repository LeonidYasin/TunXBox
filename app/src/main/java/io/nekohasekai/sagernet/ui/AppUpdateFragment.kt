package io.nekohasekai.sagernet.ui

import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ProgressBar
import android.widget.TextView
import io.nekohasekai.sagernet.BuildConfig
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.ui.update.*
import kotlinx.coroutines.*
import java.io.File

/** Explicit foreground work only; closing/background pauses download, never silently installs. */
class AppUpdateFragment : ToolbarFragment(R.layout.layout_app_updates) {
    private var scope=MainScope()
    private var job: Job?=null
    private var busy=false
    private var offer: UpdateBuild?=null
    private var ready: File?=null
    private var pendingInstall=false
    private var progressEpoch=0L
    private var restoreEpoch=0L
    private lateinit var updater: GitHubUpdater
    private lateinit var status: TextView
    private lateinit var progress: ProgressBar
    private lateinit var check: Button
    private lateinit var versions: Button
    private lateinit var download: Button
    private lateinit var install: Button
    private lateinit var pause: Button
    private lateinit var stable: RadioButton
    private lateinit var details: Button
    private lateinit var test: RadioButton
    override fun onViewCreated(view: View,savedInstanceState: Bundle?) {
        super.onViewCreated(view,savedInstanceState)
        toolbar.setTitle(R.string.menu_app_updates)
        offer=null;ready=null;pendingInstall=false;busy=false
        scope=MainScope();updater=GitHubUpdater(requireContext().applicationContext)
        status=view.findViewById(R.id.update_status);progress=view.findViewById(R.id.update_progress)
        // ScrollView.initScrollView() enables focus after superclass XML attributes.
        // Enforce read-only preview after inflation, on every recreated view.
        view.findViewById<android.widget.ScrollView>(R.id.update_log_scroll).apply {
            isFocusableInTouchMode=false;isFocusable=false
            descendantFocusability=android.view.ViewGroup.FOCUS_BLOCK_DESCENDANTS
        }
        view.findViewById<android.widget.ScrollView>(R.id.update_page_scroll).apply {
            isFocusableInTouchMode=false;isFocusable=false
            descendantFocusability=android.view.ViewGroup.FOCUS_AFTER_DESCENDANTS
        }
        check=view.findViewById(R.id.update_check);versions=view.findViewById(R.id.update_versions)
        download=view.findViewById(R.id.update_download)
        install=view.findViewById(R.id.update_install);pause=view.findViewById(R.id.update_pause)
        stable=view.findViewById(R.id.update_stable);test=view.findViewById(R.id.update_test)
        details=view.findViewById(R.id.update_details)
        details.setOnClickListener {showDetails()}
        view.findViewById<RadioGroup>(R.id.update_channels).check(if(arguments?.getBoolean("test")==true) R.id.update_test else R.id.update_stable)
        view.findViewById<RadioGroup>(R.id.update_channels).setOnCheckedChangeListener { _,_ ->
            restoreEpoch++;offer=null;ready=null;pendingInstall=false;restoreCachedState()
        }
        check.setOnClickListener { checkLatest() }
        versions.setOnClickListener { pickVersion() }
        download.setOnClickListener { downloadApk() }
        pause.setOnClickListener {
            progressEpoch++;job?.cancel();busy=false
            showPaused();render()
        }
        install.setOnClickListener { installReady() }
        restoreCachedState()
    }
    private fun currentChannel(): UpdateChannel = if(test.isChecked) UpdateChannel.TEST else UpdateChannel.STABLE
    private fun restoreCachedState() {
        if(view==null||busy)return
        val channel=currentChannel()
        if(!updater.hasCachedMetadata(channel)) {
            offer=null;ready=null;status.setText(R.string.update_idle);render();return
        }
        val expectedChannel=channel
        val epoch=++restoreEpoch
        offer=null;ready=null;status.setText(R.string.update_idle);render()
        scope.launch {
            val cached=withContext(Dispatchers.IO) { updater.loadCachedState(expectedChannel) }
            if(!isAdded||view==null||busy||restoreEpoch!=epoch||currentChannel()!=expectedChannel) return@launch
            if(cached==null||cached.alreadyInstalled) {
                offer=null;ready=null;status.setText(R.string.update_idle);render();return@launch
            }
            applyCachedState(cached)
        }
    }
    private fun applyCachedState(cached: CachedUpdateState) {
        offer=cached.build
        ready=cached.readyFile
        if(cached.readyFile!=null) {
            status.text=getString(R.string.update_cached_ready,BuildConfig.VERSION_NAME,cached.build.version,cached.build.versionCode,cached.build.offer.apk.name,cached.build.offer.apk.size,cached.readyFile.absolutePath)
        } else if(cached.savedBytes>0L) {
            status.text=getString(R.string.update_cached_partial,BuildConfig.VERSION_NAME,cached.build.version,cached.build.versionCode,cached.build.offer.apk.name,cached.savedBytes,cached.build.offer.apk.size)
        } else {
            status.text=getString(R.string.update_offer,BuildConfig.VERSION_NAME,cached.build.version,cached.build.versionCode,cached.build.offer.apk.name,cached.build.offer.apk.size,cached.build.commit)
        }
        render()
    }
    private fun render() {
        if(view==null)return
        stable.isEnabled=!busy;test.isEnabled=!busy;check.isEnabled=!busy;versions.isEnabled=!busy
        download.isEnabled=!busy&&offer!=null;install.isEnabled=!busy&&ready!=null;pause.isEnabled=busy
        progress.visibility=if(busy) View.VISIBLE else View.GONE
        updateFocusOrder()
    }
    /** Enabled actions only. Status text has no keyboard focus or movement-method trap. */
    internal fun updateFocusOrder() {
        val controls=listOf(stable,test,check,download,pause,install,details,versions)
        val enabled=controls.filter {it.isEnabled&&it.visibility==View.VISIBLE}
        controls.forEach {button ->
            button.nextFocusUpId=View.NO_ID;button.nextFocusDownId=View.NO_ID
            button.setOnKeyListener {_,key,event ->
                if(event.action!=android.view.KeyEvent.ACTION_DOWN||key !in listOf(android.view.KeyEvent.KEYCODE_DPAD_UP,android.view.KeyEvent.KEYCODE_DPAD_DOWN))false
                else {
                    val targetId=if(key==android.view.KeyEvent.KEYCODE_DPAD_UP)button.nextFocusUpId else button.nextFocusDownId
                    val target=view?.findViewById<View>(targetId)
                    // ScrollView.arrowScroll otherwise spends several Down presses on a tall status pane.
                    if(target!=null&&target.isEnabled&&target.visibility==View.VISIBLE) {target.requestFocus();true} else false
                }
            }
        }
        enabled.forEachIndexed {index,button ->
            button.nextFocusUpId=enabled.getOrNull(index-1)?.id?:View.NO_ID
            button.nextFocusDownId=enabled.getOrNull(index+1)?.id?:button.id
        }
    }
    private fun showDetails() {
        val current=androidx.appcompat.app.AlertDialog.Builder(requireContext())
            .setTitle(R.string.update_status_title).setMessage(status.text.toString())
            .setPositiveButton(android.R.string.ok,null).show()
        // Full reader is explicit; selection/scrolling never intercepts the primary action path.
        current.findViewById<TextView>(android.R.id.message)?.setTextIsSelectable(true)
        io.nekohasekai.sagernet.group.SubscriptionUpdatePresentation.focusClose(current)
    }
    private fun work(action: suspend ()->Unit) {
        if(busy)return;busy=true;render()
        job=scope.launch {
            val thisJob=currentCoroutineContext()[Job]
            try { action() }
            catch(cancelled: CancellationException) { throw cancelled }
            catch(error: Exception) { if(isAdded&&view!=null) status.text=getString(R.string.update_error,error.message?:error.javaClass.simpleName) }
            finally { if(job===thisJob) {busy=false;render()} }
        }
    }
    private fun checkLatest() {
        restoreEpoch++;ready=null;pendingInstall=false;status.setText(R.string.update_checking);progress.isIndeterminate=true
        val channel=currentChannel()
        work {
            try {
                val build=withContext(Dispatchers.IO) { updater.check(channel) }
                applySelectedBuild(build)
            } catch(cancelled: CancellationException) {
                throw cancelled
            } catch(error: Exception) {
                val cached=withContext(Dispatchers.IO) { updater.loadCachedState(channel) }
                if(cached!=null&&!cached.alreadyInstalled) {
                    offer=cached.build;ready=cached.readyFile
                    if(cached.readyFile!=null) {
                        status.text=getString(R.string.update_check_failed_cached_ready,error.message?:error.javaClass.simpleName,cached.build.version,cached.build.versionCode)
                        return@work
                    }
                }
                throw error
            }
        }
    }
    private fun pickVersion() {
        restoreEpoch++;pendingInstall=false;status.setText(R.string.update_versions_loading);progress.isIndeterminate=true
        val channel=currentChannel()
        work {
            val list=withContext(Dispatchers.IO) { updater.listReleases(channel,includeOlder=true) }
            if(!isAdded||view==null)return@work
            if(list.isEmpty()) {
                status.setText(R.string.update_versions_empty)
                return@work
            }
            val currentCode=BuildConfig.VERSION_CODE.toLong()
            val cachedStates=withContext(Dispatchers.IO) { list.map { updater.cachedReadyFileOrNull(it)!=null } }
            val labels=list.mapIndexed { idx, b ->
                val relation=when {
                    b.versionCode==currentCode -> getString(R.string.update_version_badge_current)
                    b.versionCode<currentCode -> getString(R.string.update_version_badge_downgrade)
                    else -> getString(R.string.update_version_badge_upgrade)
                }
                val cacheTag=if(cachedStates[idx]) " · "+getString(R.string.update_version_badge_cached) else ""
                "${b.version} (vc${b.versionCode}) · $relation$cacheTag"
            }.toTypedArray()
            val channelTitle=getString(if(channel==UpdateChannel.TEST) R.string.update_channel_test else R.string.update_channel_stable)
            androidx.appcompat.app.AlertDialog.Builder(requireContext())
                .setTitle(getString(R.string.update_versions_dialog_title,channelTitle))
                .setItems(labels) { _, which ->
                    val chosen=list.getOrNull(which) ?: return@setItems
                    scope.launch {
                        if(!isAdded||view==null)return@launch
                        applySelectedBuild(chosen)
                        render()
                    }
                }
                .setNegativeButton(android.R.string.cancel,null)
                .show()
        }
    }
    private suspend fun applySelectedBuild(build: UpdateBuild) {
        offer=build
        val existingReady=withContext(Dispatchers.IO) { updater.cachedReadyFileOrNull(build) }
        ready=existingReady
        if(existingReady!=null) {
            status.text=getString(R.string.update_cached_ready,BuildConfig.VERSION_NAME,build.version,build.versionCode,build.offer.apk.name,build.offer.apk.size,existingReady.absolutePath)
        } else {
            status.text=getString(R.string.update_offer,BuildConfig.VERSION_NAME,build.version,build.versionCode,build.offer.apk.name,build.offer.apk.size,build.commit)
            val saved=withContext(Dispatchers.IO) { updater.savedBytes(build) }
            if(saved>0)status.append("\n\n"+getString(R.string.update_saved_bytes,saved,build.offer.apk.size))
        }
        val currentCode=BuildConfig.VERSION_CODE.toLong()
        if(build.versionCode==currentCode) {
            status.append("\n\n"+getString(R.string.update_same_version))
        } else if(build.versionCode<currentCode) {
            status.append("\n\n"+getString(R.string.update_downgrade_notice,BuildConfig.VERSION_NAME,build.version))
        }
    }
    private fun downloadApk() {
        val build=offer?:return;pendingInstall=false;progress.isIndeterminate=false;progress.max=1000
        val epoch=++progressEpoch
        work {
            try {
                val result=withContext(Dispatchers.IO) { updater.download(build) { p ->
                    scope.launch {
                        if(view!=null&&busy&&progressEpoch==epoch) {
                            progress.progress=(p.bytes*1000/p.total).toInt()
                            status.text=DownloadFeedback.text(requireContext(),p)
                        }
                    }
                } }
                progressEpoch++;ready=result.file
                status.text=getString(R.string.update_ready,result.file.absolutePath,result.signatures.installed.joinToString(),result.signatures.downloaded.joinToString())
                if(build.versionCode<BuildConfig.VERSION_CODE.toLong()) {
                    status.append("\n\n"+getString(R.string.update_downgrade_notice,BuildConfig.VERSION_NAME,build.version))
                }
            } catch(cancelled: CancellationException) {
                throw cancelled
            } catch(error: Exception) {
                val saved=withContext(Dispatchers.IO) { updater.savedBytes(build) }
                if(saved>0L&&isAdded&&view!=null) {
                    status.text=getString(R.string.update_download_failed_resumable,error.message?:error.javaClass.simpleName,saved,build.offer.apk.size)
                } else {
                    throw error
                }
            }
        }
    }
    private fun installReady() {
        val build=offer?:return;val file=ready?:return
        work {
            withContext(Dispatchers.IO) { updater.verifyReady(file,build) }
            if(!isResumed||!isAdded)return@work
            if(build.versionCode<BuildConfig.VERSION_CODE.toLong()) {
                showDowngradeDialog(build,file)
                return@work
            }
            launchSystemInstaller(build,file)
        }
    }
    private suspend fun launchSystemInstaller(build: UpdateBuild,file: File) {
        pendingInstall=!updater.canInstall()
        withContext(Dispatchers.IO) {UpdateReceipt.expect(requireContext().applicationContext,build.versionCode)}
        try {updater.install(requireActivity(),file)} catch(error: Exception) {UpdateReceipt.clearExpected(requireContext());throw error}
        status.setText(if(pendingInstall) R.string.update_install_permission else R.string.update_install_launched)
    }
    private fun showDowngradeDialog(build: UpdateBuild,file: File) {
        val currentCode=BuildConfig.VERSION_CODE.toLong()
        val adbCmd="adb install -r -d ${build.offer.apk.name}"
        val options=arrayOf(
            getString(R.string.update_downgrade_export_and_uninstall),
            getString(R.string.update_downgrade_export_only),
            getString(R.string.update_downgrade_try_install),
            getString(R.string.update_downgrade_copy_adb),
        )
        androidx.appcompat.app.AlertDialog.Builder(requireContext())
            .setTitle(getString(R.string.update_downgrade_dialog_title,build.version))
            .setMessage(getString(R.string.update_downgrade_dialog_body,build.versionCode,currentCode))
            .setItems(options) { _, which ->
                when(which) {
                    0 -> scope.launch {
                        val exported=runCatching { withContext(Dispatchers.IO) { updater.exportVerifiedApkToDownloads(file,build.offer.apk.name) } }
                        exported.onSuccess { path ->
                            if(!isAdded||view==null)return@onSuccess
                            status.text=getString(R.string.update_downgrade_exported,path)
                            val uninstallIntent=android.content.Intent(
                                android.content.Intent.ACTION_DELETE,
                                android.net.Uri.parse("package:${requireContext().packageName}"),
                            )
                            startActivity(uninstallIntent)
                        }.onFailure { err ->
                            if(isAdded&&view!=null) status.text=getString(R.string.update_error,err.message?:err.javaClass.simpleName)
                        }
                    }
                    1 -> scope.launch {
                        val exported=runCatching { withContext(Dispatchers.IO) { updater.exportVerifiedApkToDownloads(file,build.offer.apk.name) } }
                        exported.onSuccess { path ->
                            if(isAdded&&view!=null) status.text=getString(R.string.update_downgrade_exported,path)
                        }.onFailure { err ->
                            if(isAdded&&view!=null) status.text=getString(R.string.update_error,err.message?:err.javaClass.simpleName)
                        }
                    }
                    2 -> scope.launch {
                        runCatching {
                            withContext(Dispatchers.IO) { updater.verifyReady(file,build) }
                            if(isResumed&&isAdded) launchSystemInstaller(build,file)
                        }.onFailure { err ->
                            if(isAdded&&view!=null) status.text=getString(R.string.update_error,err.message?:err.javaClass.simpleName)
                        }
                    }
                    3 -> {
                        io.nekohasekai.sagernet.SagerNet.trySetPrimaryClip(adbCmd)
                        status.text=getString(R.string.update_downgrade_adb_copied,adbCmd)
                    }
                }
            }
            .setNegativeButton(android.R.string.cancel,null)
            .show()
    }
    private fun showPaused() {
        val build=offer
        status.text=if(build==null)getString(R.string.update_paused) else getString(R.string.update_paused_bytes,updater.savedBytes(build),build.offer.apk.size)
    }
    override fun onResume() {
        super.onResume()
        if(pendingInstall&&view!=null&&!busy&&updater.canInstall()) {pendingInstall=false;installReady()}
        else if(view!=null&&!busy&&offer==null) {restoreCachedState()}
    }
    override fun onStop() {
        if(busy) {progressEpoch++;job?.cancel();busy=false;if(view!=null) {showPaused();render()} }
        super.onStop()
    }
    override fun onDestroyView() {progressEpoch++;pendingInstall=false;job?.cancel();scope.cancel();super.onDestroyView()}
}
