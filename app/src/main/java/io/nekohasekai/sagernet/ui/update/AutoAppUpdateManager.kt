package io.nekohasekai.sagernet.ui.update

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.text.format.Formatter
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequest
import androidx.work.WorkerParameters
import androidx.work.multiprocess.RemoteWorkManager
import io.nekohasekai.sagernet.BuildConfig
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.ktx.Logs
import io.nekohasekai.sagernet.ktx.isPreview
import io.nekohasekai.sagernet.ui.MainActivity
import io.nekohasekai.sagernet.ui.MainActivityTv
import io.nekohasekai.sagernet.ui.tv.TvUiPreferences
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

enum class AutoUpdatePhase {
    IDLE,
    CHECKING,
    UP_TO_DATE,
    AVAILABLE,
    DOWNLOADING,
    READY,
    ERROR,
}

data class AutoUpdateSnapshot(
    val phase: AutoUpdatePhase = AutoUpdatePhase.IDLE,
    val channel: UpdateChannel = UpdateChannel.STABLE,
    val checkedAtMs: Long = 0L,
    val version: String = "",
    val versionCode: Long = 0L,
    val apkName: String = "",
    val apkUrl: String = "",
    val apkSize: Long = 0L,
    val commit: String = "",
    val abis: Set<String> = emptySet(),
    val sha256: String = "",
    val downloadedBytes: Long = 0L,
    val totalBytes: Long = 0L,
    val bytesPerSecond: Long = 0L,
    val readyFilePath: String = "",
    val lastError: String = "",
) {
    fun hasNewerVersion(currentVersionCode: Long): Boolean = versionCode > currentVersionCode

    fun progressPercent(): Int {
        if (totalBytes <= 0L) return 0
        return ((downloadedBytes * 100L) / totalBytes).toInt().coerceIn(0, 100)
    }

    fun toUpdateBuild(): UpdateBuild? {
        if (version.isBlank() || versionCode <= 0L || apkName.isBlank() || apkUrl.isBlank() || apkSize <= 0L || sha256.isBlank() || commit.isBlank() || abis.isEmpty()) {
            return null
        }
        return UpdateBuild(
            offer = UpdateOffer(ReleaseAsset(apkName, apkUrl, apkSize)),
            version = version,
            versionCode = versionCode,
            commit = commit,
            abis = abis,
            sha256 = sha256,
        )
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("phase", phase.name)
        put("channel", channel.name)
        put("checkedAtMs", checkedAtMs)
        put("version", version)
        put("versionCode", versionCode)
        put("apkName", apkName)
        put("apkUrl", apkUrl)
        put("apkSize", apkSize)
        put("commit", commit)
        put("abis", JSONArray(abis.sorted()))
        put("sha256", sha256)
        put("downloadedBytes", downloadedBytes)
        put("totalBytes", totalBytes)
        put("bytesPerSecond", bytesPerSecond)
        put("readyFilePath", readyFilePath)
        put("lastError", lastError)
    }

    companion object {
        fun fromJson(json: JSONObject, defaultChannel: UpdateChannel): AutoUpdateSnapshot {
            val parsedPhase = runCatching { AutoUpdatePhase.valueOf(json.optString("phase", "IDLE")) }
                .getOrDefault(AutoUpdatePhase.IDLE)
            val parsedChannel = runCatching { UpdateChannel.valueOf(json.optString("channel", defaultChannel.name)) }
                .getOrDefault(defaultChannel)
            val abiArray = json.optJSONArray("abis")
            val abis = buildSet {
                if (abiArray != null) {
                    for (i in 0 until abiArray.length()) {
                        abiArray.optString(i).takeIf { it.isNotBlank() }?.let(::add)
                    }
                }
            }
            return AutoUpdateSnapshot(
                phase = parsedPhase,
                channel = parsedChannel,
                checkedAtMs = json.optLong("checkedAtMs", 0L),
                version = json.optString("version", ""),
                versionCode = json.optLong("versionCode", 0L),
                apkName = json.optString("apkName", ""),
                apkUrl = json.optString("apkUrl", ""),
                apkSize = json.optLong("apkSize", 0L),
                commit = json.optString("commit", ""),
                abis = abis,
                sha256 = json.optString("sha256", ""),
                downloadedBytes = json.optLong("downloadedBytes", 0L),
                totalBytes = json.optLong("totalBytes", 0L),
                bytesPerSecond = json.optLong("bytesPerSecond", 0L),
                readyFilePath = json.optString("readyFilePath", ""),
                lastError = json.optString("lastError", ""),
            )
        }
    }
}

/**
 * Pure coordination rules kept framework-free for deterministic JVM unit testing.
 */
object AutoAppUpdatePolicy {
    const val CHECK_INTERVAL_MS: Long = 60L * 60L * 1000L

    fun defaultChannel(previewBuild: Boolean): UpdateChannel =
        if (previewBuild) UpdateChannel.TEST else UpdateChannel.STABLE

    fun isCheckDue(
        checkedAtMs: Long,
        nowMs: Long,
        intervalMs: Long = CHECK_INTERVAL_MS,
    ): Boolean {
        if (checkedAtMs <= 0L) return true
        if (nowMs < checkedAtMs) return true
        return (nowMs - checkedAtMs) >= intervalMs
    }

    fun sanitizeLoadedSnapshot(
        snapshot: AutoUpdateSnapshot,
        currentVersionCode: Long,
        readyFileExists: (String) -> Boolean,
    ): AutoUpdateSnapshot {
        if (snapshot.versionCode in 1L..currentVersionCode && snapshot.phase in setOf(
                AutoUpdatePhase.AVAILABLE,
                AutoUpdatePhase.DOWNLOADING,
                AutoUpdatePhase.READY,
            )
        ) {
            return snapshot.copy(
                phase = AutoUpdatePhase.UP_TO_DATE,
                readyFilePath = "",
                downloadedBytes = 0L,
                totalBytes = 0L,
                bytesPerSecond = 0L,
                lastError = "",
            )
        }
        if (snapshot.phase == AutoUpdatePhase.READY) {
            val validReady = snapshot.readyFilePath.isNotBlank() && readyFileExists(snapshot.readyFilePath)
            if (!validReady) {
                val fallbackPhase = if (snapshot.hasNewerVersion(currentVersionCode) && snapshot.toUpdateBuild() != null) {
                    AutoUpdatePhase.AVAILABLE
                } else {
                    AutoUpdatePhase.IDLE
                }
                return snapshot.copy(
                    phase = fallbackPhase,
                    readyFilePath = "",
                    downloadedBytes = 0L,
                    bytesPerSecond = 0L,
                )
            }
        }
        return snapshot
    }
}

/**
 * Background hourly update checker & downloader shared between `:bg` (WorkManager) and `:app` UI.
 * Downloaded APKs remain strictly verified via [GitHubUpdater] and never install silently.
 */
object AutoAppUpdateManager {
    private const val WORK_NAME = "AutoAppUpdate"
    private const val STATE_FILE = "app_update_auto_state_v1.json"
    private const val PREF_FILE = "app_update_auto_prefs_v1"
    private const val PREF_NOTIFIED_VERSION = "notified_version_code"
    private const val PREF_NOTIFIED_SHA = "notified_sha256"
    private const val NOTIFY_ID_READY = 1332
    private const val CHANNEL_ID = "app_updates"
    private const val RESUME_SETTLE_DELAY_MS = 1500L
    const val ACTION_STATE_CHANGED = "io.nekohasekai.sagernet.ACTION_APP_UPDATE_STATE_CHANGED"

    private val fileLock = Any()
    private val runMutex = Mutex()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val listeners = CopyOnWriteArrayList<(AutoUpdateSnapshot) -> Unit>()

    @Volatile
    private var lastAttemptElapsedMs: Long = 0L

    fun addListener(listener: (AutoUpdateSnapshot) -> Unit) {
        listeners.addIfAbsent(listener)
    }

    fun removeListener(listener: (AutoUpdateSnapshot) -> Unit) {
        listeners.remove(listener)
    }

    fun defaultChannel(): UpdateChannel = AutoAppUpdatePolicy.defaultChannel(isPreview)

    fun readSnapshot(context: Context): AutoUpdateSnapshot {
        val appContext = context.applicationContext ?: context
        val raw = synchronized(fileLock) {
            val f = stateFile(appContext)
            if (!f.isFile) return@synchronized AutoUpdateSnapshot(channel = defaultChannel())
            runCatching {
                AutoUpdateSnapshot.fromJson(JSONObject(f.readText()), defaultChannel())
            }.getOrElse {
                AutoUpdateSnapshot(channel = defaultChannel())
            }
        }
        return AutoAppUpdatePolicy.sanitizeLoadedSnapshot(
            snapshot = raw,
            currentVersionCode = BuildConfig.VERSION_CODE.toLong(),
            readyFileExists = { path -> File(path).isFile },
        )
    }

    fun schedulePeriodic(context: Context) {
        val appContext = context.applicationContext ?: context
        runCatching {
            val request = PeriodicWorkRequest.Builder(
                Worker::class.java,
                1L,
                TimeUnit.HOURS,
            ).setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build(),
            ).build()
            RemoteWorkManager.getInstance(appContext).enqueueUniquePeriodicWork(
                WORK_NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                request,
            )
        }.onFailure { Logs.w("AutoAppUpdate schedulePeriodic failed", it) }
    }

    fun maybeCheckOnResume(context: Context) {
        val appContext = context.applicationContext ?: context
        scope.launch {
            delay(RESUME_SETTLE_DELAY_MS)
            val snapshot = readSnapshot(appContext)
            val nowMs = System.currentTimeMillis()
            if (!AutoAppUpdatePolicy.isCheckDue(snapshot.checkedAtMs, nowMs)) return@launch
            val elapsedNow = android.os.SystemClock.elapsedRealtime()
            if (lastAttemptElapsedMs > 0L && (elapsedNow - lastAttemptElapsedMs) < 60_000L) return@launch
            if (!hasInternetCapability(appContext)) return@launch
            checkAndDownload(appContext, force = false)
        }
    }

    fun triggerImmediateCheck(context: Context) {
        val appContext = context.applicationContext ?: context
        scope.launch {
            checkAndDownload(appContext, force = true)
        }
    }

    suspend fun checkAndDownload(context: Context, force: Boolean = false): AutoUpdateSnapshot {
        val appContext = context.applicationContext ?: context
        if (!runMutex.tryLock()) return readSnapshot(appContext)
        try {
            val channel = defaultChannel()
            val previous = readSnapshot(appContext)
            val nowMs = System.currentTimeMillis()
            if (!force && !AutoAppUpdatePolicy.isCheckDue(previous.checkedAtMs, nowMs)) {
                return previous
            }
            lastAttemptElapsedMs = android.os.SystemClock.elapsedRealtime()
            val preservedReady = previous.takeIf {
                it.phase == AutoUpdatePhase.READY &&
                    it.hasNewerVersion(BuildConfig.VERSION_CODE.toLong()) &&
                    it.readyFilePath.isNotBlank() &&
                    File(it.readyFilePath).isFile
            }
            if (preservedReady == null) {
                publish(
                    appContext,
                    previous.copy(
                        phase = AutoUpdatePhase.CHECKING,
                        channel = channel,
                        lastError = "",
                    ),
                )
            }
            val updater = GitHubUpdater(appContext)
            val build = try {
                updater.check(channel)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                val checkedAt = System.currentTimeMillis()
                val next = if (preservedReady != null) {
                    preservedReady.copy(
                        checkedAtMs = checkedAt,
                        lastError = error.message ?: error.javaClass.simpleName,
                    )
                } else {
                    previous.copy(
                        phase = AutoUpdatePhase.ERROR,
                        channel = channel,
                        checkedAtMs = checkedAt,
                        lastError = error.message ?: error.javaClass.simpleName,
                    )
                }
                publish(appContext, next)
                return next
            }

            val currentCode = BuildConfig.VERSION_CODE.toLong()
            if (build.versionCode <= currentCode) {
                cleanupStaleCaches(appContext, keepReadyName = null, keepPartialName = null)
                val upToDate = AutoUpdateSnapshot(
                    phase = AutoUpdatePhase.UP_TO_DATE,
                    channel = channel,
                    checkedAtMs = System.currentTimeMillis(),
                    version = build.version,
                    versionCode = build.versionCode,
                    apkName = build.offer.apk.name,
                    apkUrl = build.offer.apk.url,
                    apkSize = build.offer.apk.size,
                    commit = build.commit,
                    abis = build.abis,
                    sha256 = build.sha256,
                )
                publish(appContext, upToDate)
                return upToDate
            }

            if (preservedReady != null && preservedReady.versionCode == build.versionCode && preservedReady.sha256 == build.sha256) {
                val refreshed = preservedReady.copy(checkedAtMs = System.currentTimeMillis(), lastError = "")
                publish(appContext, refreshed)
                return refreshed
            }

            val existingReady = File(File(appContext.cacheDir, "updates"), build.offer.apk.name)
            if (existingReady.isFile && runCatching { updater.verifyReady(existingReady, build) }.isSuccess) {
                cleanupStaleCaches(
                    appContext,
                    keepReadyName = existingReady.name,
                    keepPartialName = updater.partialFile(build).name,
                )
                val ready = buildReadySnapshot(channel, build, existingReady)
                publish(appContext, ready)
                notifyUpdateReady(appContext, ready)
                return ready
            }

            var lastProgressBroadcastMs = 0L
            val initialBytes = updater.savedBytes(build)
            val downloadingBase = AutoUpdateSnapshot(
                phase = AutoUpdatePhase.DOWNLOADING,
                channel = channel,
                checkedAtMs = System.currentTimeMillis(),
                version = build.version,
                versionCode = build.versionCode,
                apkName = build.offer.apk.name,
                apkUrl = build.offer.apk.url,
                apkSize = build.offer.apk.size,
                commit = build.commit,
                abis = build.abis,
                sha256 = build.sha256,
                downloadedBytes = initialBytes,
                totalBytes = build.offer.apk.size,
            )
            publish(appContext, downloadingBase)

            return try {
                val verified = updater.download(build) { progress ->
                    val elapsed = android.os.SystemClock.elapsedRealtime()
                    if (progress.bytes >= progress.total || elapsed - lastProgressBroadcastMs >= 1000L) {
                        lastProgressBroadcastMs = elapsed
                        publish(
                            appContext,
                            downloadingBase.copy(
                                downloadedBytes = progress.bytes,
                                totalBytes = progress.total,
                                bytesPerSecond = progress.bytesPerSecond,
                            ),
                        )
                    }
                }
                cleanupStaleCaches(
                    appContext,
                    keepReadyName = verified.file.name,
                    keepPartialName = updater.partialFile(build).name,
                )
                val ready = buildReadySnapshot(channel, build, verified.file)
                publish(appContext, ready)
                notifyUpdateReady(appContext, ready)
                ready
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                val saved = updater.savedBytes(build)
                val failed = downloadingBase.copy(
                    phase = AutoUpdatePhase.AVAILABLE,
                    checkedAtMs = System.currentTimeMillis(),
                    downloadedBytes = saved,
                    bytesPerSecond = 0L,
                    lastError = error.message ?: error.javaClass.simpleName,
                )
                publish(appContext, failed)
                failed
            }
        } finally {
            runMutex.unlock()
        }
    }

    fun cleanupObsoleteOnStartup(context: Context) {
        val appContext = context.applicationContext ?: context
        val snapshot = readSnapshot(appContext)
        val keepReady = snapshot.takeIf {
            it.phase == AutoUpdatePhase.READY && it.hasNewerVersion(BuildConfig.VERSION_CODE.toLong())
        }?.apkName
        val keepPartial = snapshot.toUpdateBuild()?.takeIf {
            it.versionCode > BuildConfig.VERSION_CODE.toLong()
        }?.let { "partial-${it.sha256}.apk" }
        cleanupStaleCaches(appContext, keepReady, keepPartial)
    }

    private fun buildReadySnapshot(
        channel: UpdateChannel,
        build: UpdateBuild,
        readyFile: File,
    ): AutoUpdateSnapshot = AutoUpdateSnapshot(
        phase = AutoUpdatePhase.READY,
        channel = channel,
        checkedAtMs = System.currentTimeMillis(),
        version = build.version,
        versionCode = build.versionCode,
        apkName = build.offer.apk.name,
        apkUrl = build.offer.apk.url,
        apkSize = build.offer.apk.size,
        commit = build.commit,
        abis = build.abis,
        sha256 = build.sha256,
        downloadedBytes = build.offer.apk.size,
        totalBytes = build.offer.apk.size,
        readyFilePath = readyFile.absolutePath,
    )

    private fun cleanupStaleCaches(
        context: Context,
        keepReadyName: String?,
        keepPartialName: String?,
    ) {
        runCatching {
            File(context.cacheDir, "updates").listFiles()?.forEach { file ->
                if (file.isFile && file.name != keepReadyName) file.delete()
            }
            File(context.cacheDir, "update-downloads").listFiles()?.forEach { file ->
                if (file.isFile && file.name != keepPartialName) file.delete()
            }
        }
    }

    private fun publish(context: Context, snapshot: AutoUpdateSnapshot) {
        synchronized(fileLock) {
            val target = stateFile(context)
            target.parentFile?.mkdirs()
            val temp = File(target.parentFile, "$STATE_FILE.tmp")
            temp.writeText(snapshot.toJson().toString())
            if (!temp.renameTo(target)) {
                target.writeText(snapshot.toJson().toString())
                temp.delete()
            }
        }
        listeners.forEach { runCatching { it(snapshot) } }
        runCatching {
            context.sendBroadcast(
                Intent(ACTION_STATE_CHANGED).setPackage(context.packageName),
                "${context.packageName}.SERVICE",
            )
        }
    }

    private fun notifyUpdateReady(context: Context, snapshot: AutoUpdateSnapshot) {
        if (snapshot.phase != AutoUpdatePhase.READY || !snapshot.hasNewerVersion(BuildConfig.VERSION_CODE.toLong())) {
            return
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        runCatching {
            val prefs = context.getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE)
            val prevCode = prefs.getLong(PREF_NOTIFIED_VERSION, 0L)
            val prevSha = prefs.getString(PREF_NOTIFIED_SHA, "")
            if (prevCode == snapshot.versionCode && prevSha == snapshot.sha256) return
            prefs.edit()
                .putLong(PREF_NOTIFIED_VERSION, snapshot.versionCode)
                .putString(PREF_NOTIFIED_SHA, snapshot.sha256)
                .apply()

            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= 26) {
                manager.createNotificationChannel(
                    NotificationChannel(
                        CHANNEL_ID,
                        context.getString(R.string.menu_app_updates),
                        NotificationManager.IMPORTANCE_DEFAULT,
                    ),
                )
            }
            val launch = Intent(
                context,
                if (TvUiPreferences.phoneMode) MainActivity::class.java else MainActivityTv::class.java,
            ).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            val pending = PendingIntent.getActivity(
                context,
                NOTIFY_ID_READY,
                launch,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val sizeText = Formatter.formatShortFileSize(context, snapshot.apkSize)
            manager.notify(
                NOTIFY_ID_READY,
                NotificationCompat.Builder(context, CHANNEL_ID)
                    .setSmallIcon(R.drawable.ic_baseline_update_24)
                    .setContentTitle(context.getString(R.string.tv_update_ready_title, snapshot.version))
                    .setContentText(context.getString(R.string.tv_update_ready_subtitle, sizeText))
                    .setContentIntent(pending)
                    .setAutoCancel(true)
                    .build(),
            )
        }
    }

    private fun hasInternetCapability(context: Context): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
        return if (Build.VERSION.SDK_INT >= 23) {
            val active = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(active) ?: return false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        } else {
            @Suppress("DEPRECATION")
            cm.activeNetworkInfo?.isConnected == true
        }
    }

    private fun stateFile(context: Context): File = File(context.filesDir, STATE_FILE)

    class Worker(
        appContext: Context,
        params: WorkerParameters,
    ) : CoroutineWorker(appContext, params) {
        override suspend fun doWork(): Result {
            checkAndDownload(applicationContext, force = false)
            return Result.success()
        }
    }
}
