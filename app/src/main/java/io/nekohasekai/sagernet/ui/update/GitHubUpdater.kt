// Adapted from LeonidYasin/proxydroid e976d8b2870a (GPL); TunXBox metadata and signing pin; see docs/app-updates.md.
package io.nekohasekai.sagernet.ui.update

import android.content.ClipData
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.Settings
import androidx.core.content.FileProvider
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import io.nekohasekai.sagernet.BuildConfig
import org.json.JSONArray
import org.json.JSONObject

data class VerifiedDownload(val file: File, val signatures: SignatureReport)

data class CachedUpdateState(
    val build: UpdateBuild,
    val readyFile: File?,
    val savedBytes: Long,
    val alreadyInstalled: Boolean,
)

/** Framework-free serialization & validation for cached release metadata. */
object UpdateOfferCachePolicy {
    private val sha256Pattern = Regex("[0-9a-f]{64}")
    private val commitPattern = Regex("[0-9a-f]{40}")
    private val apkNamePattern = Regex("[A-Za-z0-9._-]+\\.apk")

    fun encode(build: UpdateBuild, checkedAtMs: Long = System.currentTimeMillis()): JSONObject =
        JSONObject()
            .put("version", build.version)
            .put("versionCode", build.versionCode)
            .put("apkName", build.offer.apk.name)
            .put("apkUrl", build.offer.apk.url)
            .put("apkSize", build.offer.apk.size)
            .put("commit", build.commit)
            .put("abis", JSONArray(build.abis.sorted()))
            .put("sha256", build.sha256)
            .put("checkedAtMs", checkedAtMs)

    fun decode(raw: String, currentCode: Long, minVersionCode: Long = currentCode): UpdateBuild? = runCatching {
        val json = JSONObject(raw)
        val version = json.optString("version", "").trim()
        val versionCode = json.optLong("versionCode", 0L)
        val apkName = json.optString("apkName", "").trim()
        val apkUrl = json.optString("apkUrl", "").trim()
        val apkSize = json.optLong("apkSize", 0L)
        val commit = json.optString("commit", "").trim()
        val sha256 = json.optString("sha256", "").trim()
        val abisArr = json.optJSONArray("abis") ?: JSONArray()
        val abis = (0 until abisArr.length()).mapNotNull { i ->
            abisArr.optString(i, "").trim().takeIf { it.isNotEmpty() }
        }.toSet()
        if (version.isEmpty() || versionCode < minVersionCode || versionCode <= 0L) return null
        if (!apkNamePattern.matches(apkName) || !apkName.startsWith("TunXBox-")) return null
        if (!ReleaseCatalog.trustedAssetUrl(apkUrl)) return null
        if (apkSize !in 1L..ResumableDownload.MAX_BYTES) return null
        if (!commitPattern.matches(commit) || !sha256Pattern.matches(sha256)) return null
        if (abis.isEmpty()) return null
        UpdateBuild(
            offer = UpdateOffer(ReleaseAsset(apkName, apkUrl, apkSize)),
            version = version,
            versionCode = versionCode,
            commit = commit,
            abis = abis,
            sha256 = sha256,
        )
    }.getOrNull()

    fun deduplicateAndSort(builds: List<UpdateBuild>): List<UpdateBuild> =
        builds.distinctBy { it.versionCode }.sortedByDescending { it.versionCode }

    fun decodeFromAutoState(raw: String, expectedChannel: UpdateChannel, currentCode: Long): UpdateBuild? =
        runCatching {
            val snapshot = AutoUpdateSnapshot.fromJson(JSONObject(raw), expectedChannel)
            if (snapshot.channel != expectedChannel) return null
            snapshot.toUpdateBuild()?.takeIf { it.versionCode >= currentCode }
        }.getOrNull()
}

/** No API token, silent installs, world-readable downloads or signing key in APK. */
class GitHubUpdater(private val context: Context) {
    companion object {
        private val downloadLocks = java.util.concurrent.ConcurrentHashMap<String, Mutex>()
        private const val AUTO_STATE_FILE_NAME = "app_update_auto_state_v1.json"
    }
    private val allowedHosts = setOf("github.com", "api.github.com", "release-assets.githubusercontent.com", "objects.githubusercontent.com")

    private fun updatesDir(): File = File(context.cacheDir, "updates")

    private fun offerFile(channel: UpdateChannel): File =
        File(updatesDir(), "offer_${channel.name.lowercase()}.json")

    private fun connect(url: String, offset: Long = 0, download: Boolean = false): HttpURLConnection {
        var next = URL(url)
        repeat(6) {
            require(next.protocol == "https" && next.host in allowedHosts && next.userInfo == null && next.port in listOf(-1,443)) { "Untrusted update download URL" }
            val connection = next.openConnection() as HttpURLConnection
            connection.connectTimeout = 15000
            connection.readTimeout = if (download) 30_000 else 20_000
            connection.instanceFollowRedirects = false
            connection.setRequestProperty("User-Agent", "TunXBox/${BuildConfig.VERSION_NAME}")
            connection.setRequestProperty("Accept-Encoding", "identity")
            if (download && offset > 0) connection.setRequestProperty("Range", "bytes=$offset-")
            if (next.host == "api.github.com") connection.setRequestProperty("Accept", "application/vnd.github+json")
            val status = try { connection.responseCode } catch (failure: Exception) { connection.disconnect(); throw failure }
            if (status in listOf(301, 302, 303, 307, 308)) {
                val location = connection.getHeaderField("Location")
                connection.disconnect()
                require(!location.isNullOrBlank()) { "Invalid GitHub redirect" }
                next = URL(next, location)
            } else {
                if (!download && status in listOf(408, 500, 502, 503, 504)) {
                    connection.disconnect()
                    throw IOException("Temporary GitHub HTTP $status")
                }
                if (status != 200 && !(download && status in listOf(206, 408, 429, 500, 502, 503, 504))) {
                    connection.disconnect()
                    error(if (status == 403 || status == 429) "GitHub rate limit or access restriction. Please try later." else "GitHub returned HTTP $status")
                }
                return connection
            }
        }
        error("Too many GitHub redirects")
    }

    private suspend fun text(url: String, limit: Int): String {
        var lastError: IOException? = null
        repeat(3) { attempt ->
            currentCoroutineContext().ensureActive()
            try {
                val connection = connect(url)
                try {
                    connection.inputStream.use { stream ->
                        val output = java.io.ByteArrayOutputStream()
                        val buffer = ByteArray(8192)
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val n = stream.read(buffer)
                            if (n < 0) break
                            require(output.size() + n <= limit) { "GitHub response exceeds the safe size limit" }
                            output.write(buffer, 0, n)
                        }
                        return output.toString("UTF-8")
                    }
                } finally {
                    connection.disconnect()
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (io: IOException) {
                lastError = io
                if (attempt < 2) delay(400L * (attempt + 1))
            }
        }
        throw lastError ?: IOException("Failed to fetch update metadata")
    }

    suspend fun check(channel: UpdateChannel): UpdateBuild {
        val builds = listReleases(channel, includeOlder = false)
        val best = builds.maxByOrNull { it.versionCode }
            ?: error("No compatible verified release in this channel")
        saveCachedOffer(channel, best)
        return best
    }

    /**
     * Fetches verified compatible releases for [channel], optionally including older builds so
     * users can inspect, cache, or export previous signed versions for downgrade.
     */
    suspend fun listReleases(channel: UpdateChannel, includeOlder: Boolean = true): List<UpdateBuild> {
        val signers = installedSignatures()
        require(signers.size == 1) { "Installed signing certificate unavailable; update refused" }
        val raw = text("https://api.github.com/repos/LeonidYasin/TunXBox/releases?per_page=30", 4 * 1024 * 1024)
        val array = org.json.JSONArray(raw)
        val listed = (0 until array.length())
            .map { array.getJSONObject(it) }
            .filter { !it.optBoolean("draft", true) && it.optBoolean("prerelease", false) == (channel == UpdateChannel.TEST) }
            .take(if (includeOlder) 25 else 5)
            .toMutableList()
        if (channel == UpdateChannel.TEST) {
            val rollingTag = runCatching {
                org.json.JSONObject(text(io.nekohasekai.sagernet.ui.ProjectLinks.PREVIEW_API, 2 * 1024 * 1024))
            }.getOrNull()?.takeIf { !it.optBoolean("draft", true) && it.optBoolean("prerelease", false) }
            if (rollingTag != null && listed.none { it.optString("tag_name") == rollingTag.optString("tag_name") }) {
                listed.add(rollingTag)
            }
        }
        var failure: Exception? = null
        val builds = mutableListOf<UpdateBuild>()
        val currentCode = BuildConfig.VERSION_CODE.toLong()
        for (release in listed) {
            currentCoroutineContext().ensureActive()
            try {
                val metadata = ReleaseCatalog.metadataUrl(release) ?: continue
                builds.add(
                    ReleaseCatalog.readBuild(
                        release = release,
                        manifest = org.json.JSONObject(text(metadata, 64 * 1024)),
                        channel = channel,
                        supportedAbis = Build.SUPPORTED_ABIS.toList(),
                        currentCode = currentCode,
                        installedSigner = signers.single(),
                        allowOlder = includeOlder,
                    ),
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                failure = error
            }
        }
        val sorted = UpdateOfferCachePolicy.deduplicateAndSort(builds)
        if (sorted.isEmpty()) {
            throw (failure ?: IllegalArgumentException("No compatible verified release in this channel"))
        }
        return sorted
    }

    private fun saveCachedOffer(channel: UpdateChannel, build: UpdateBuild) {
        runCatching {
            val dir = updatesDir()
            if (dir.mkdirs() || dir.isDirectory) {
                val encoded = UpdateOfferCachePolicy.encode(build).toString()
                val target = offerFile(channel)
                val tmp = File(dir, "${target.name}.tmp")
                tmp.writeText(encoded, Charsets.UTF_8)
                if (!tmp.renameTo(target)) {
                    target.writeText(encoded, Charsets.UTF_8)
                    tmp.delete()
                }
            }
        }
    }

    fun hasCachedMetadata(channel: UpdateChannel): Boolean {
        if (offerFile(channel).isFile) return true
        val autoFile = File(context.filesDir, AUTO_STATE_FILE_NAME)
        return autoFile.isFile
    }

    fun cachedReadyFileOrNull(build: UpdateBuild): File? {
        val candidate = File(updatesDir(), build.offer.apk.name)
        if (!candidate.isFile || candidate.length() != build.offer.apk.size) return null
        return runCatching { verifyReady(candidate, build); candidate }.getOrNull()
    }

    fun loadCachedState(channel: UpdateChannel): CachedUpdateState? {
        val currentCode = BuildConfig.VERSION_CODE.toLong()
        val candidates = mutableListOf<UpdateBuild>()
        offerFile(channel).takeIf { it.isFile }?.let { file ->
            runCatching { file.readText(Charsets.UTF_8) }.getOrNull()
                ?.let { UpdateOfferCachePolicy.decode(it, currentCode) }
                ?.let { candidates.add(it) }
        }
        File(context.filesDir, AUTO_STATE_FILE_NAME).takeIf { it.isFile }?.let { file ->
            runCatching { file.readText(Charsets.UTF_8) }.getOrNull()
                ?.let { UpdateOfferCachePolicy.decodeFromAutoState(it, channel, currentCode) }
                ?.let { candidates.add(it) }
        }
        if (candidates.isEmpty()) return null
        val compatible = candidates.filter { candidate ->
            candidate.abis.any { abi -> abi in Build.SUPPORTED_ABIS }
        }
        if (compatible.isEmpty()) return null
        val build = compatible
            .sortedWith(
                compareByDescending<UpdateBuild> { it.versionCode }
                    .thenByDescending { File(updatesDir(), it.offer.apk.name).isFile }
                    .thenByDescending { savedBytes(it) },
            )
            .first()
        val alreadyInstalled = build.versionCode <= currentCode
        if (alreadyInstalled) {
            return CachedUpdateState(build = build, readyFile = null, savedBytes = 0L, alreadyInstalled = true)
        }
        val ready = cachedReadyFileOrNull(build)
        val saved = if (ready != null) build.offer.apk.size else savedBytes(build)
        return CachedUpdateState(build = build, readyFile = ready, savedBytes = saved, alreadyInstalled = false)
    }

    fun partialFile(build: UpdateBuild): File = File(File(context.cacheDir, "update-downloads"), "partial-${build.sha256}.apk")

    fun savedBytes(build: UpdateBuild): Long {
        val ready=File(File(context.cacheDir,"updates"),build.offer.apk.name)
        val bytes=if(ready.isFile)ready.length() else partialFile(build).length()
        return bytes.coerceIn(0,build.offer.apk.size) // Advisory only, never authorizes installation.
    }

    suspend fun download(build: UpdateBuild, progress: (DownloadProgress) -> Unit): VerifiedDownload = downloadLocks.getOrPut(build.sha256) { Mutex() }.withLock {
        val dir = File(context.cacheDir, "updates").apply { kotlin.check(mkdirs() || isDirectory) }
        val readyExisting = File(dir, build.offer.apk.name)
        if (readyExisting.isFile) {
            try {
                verifyReady(readyExisting, build)
                return@withLock VerifiedDownload(readyExisting, validatePackage(readyExisting,build))
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (invalidCache: Exception) {
                // Explicit Download must be able to repair a corrupt cached ready file.
                // Never install it or keep returning the same stale-cache failure.
                kotlin.check(readyExisting.delete()) { "Cannot remove the invalid cached APK. Clear the app cache (not app data) and retry." }
            }
        }
        val partial = partialFile(build) // Outside the provider root; suffix remains .apk for Android parser.
        val downloaded = ResumableDownload({ url, offset -> connect(url, offset, download = true) })
            .download(build.offer.apk.url, build.offer.apk.size, build.sha256, partial, progress)
        currentCoroutineContext().ensureActive()
        val signatures = validatePackage(downloaded, build)
        currentCoroutineContext().ensureActive()
        val ready = File(dir, build.offer.apk.name)
        kotlin.check(downloaded.renameTo(ready)) { "Cannot move the verified APK into installer cache; saved complete bytes retained" }
        VerifiedDownload(ready, signatures)
    }

    @Suppress("DEPRECATION")
    fun installedSignatures(): Set<String> {
        val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES or PackageManager.GET_SIGNATURES else PackageManager.GET_SIGNATURES
        return signers(context.packageManager.getPackageInfo(context.packageName, flags))
    }

    @Suppress("DEPRECATION")
    private fun validatePackage(file: File, build: UpdateBuild): SignatureReport {
        val pm = context.packageManager
        val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES or PackageManager.GET_SIGNATURES else PackageManager.GET_SIGNATURES
        val archive = pm.getPackageArchiveInfo(file.absolutePath, flags) ?: error("Downloaded file is not a valid APK")
        val installed = pm.getPackageInfo(context.packageName, flags)
        val version = if (Build.VERSION.SDK_INT >= 28) archive.longVersionCode else archive.versionCode.toLong()
        require(archive.packageName == context.packageName && version == build.versionCode && archive.versionName == build.version) { "Real APK package/version does not match the announced update" }
        require(Build.VERSION.SDK_INT < 24 || archive.applicationInfo?.minSdkVersion?.let { it <= Build.VERSION.SDK_INT } == true) { "APK requires a newer Android version" }
        val nativeAbis = java.util.zip.ZipFile(file).use { zip ->
            zip.entries().asSequence().map { it.name }
                .filter { it.startsWith("lib/") && it.endsWith(".so") }.map { it.split('/')[1] }.toSet()
        }
        require(nativeAbis==build.abis && nativeAbis.any { it in Build.SUPPORTED_ABIS }) { "Real APK native ABI differs from update metadata" }
        val report = SignatureReport(signers(installed), signers(archive))
        require(report.installed == setOf(ReleaseCatalog.PIN)) { "Installed signer is not the TunXBox release identity" }
        if (report.failure != null) throw SignatureValidationException(report)
        return report
    }

    @Suppress("DEPRECATION")
    private fun signers(info: PackageInfo): Set<String> {
        val modern = if (Build.VERSION.SDK_INT >= 28) info.signingInfo?.apkContentsSigners else null
        // OEM PackageManager may expose legacy signatures but omit signingInfo.
        // Still compare real certificate bytes; missing both is an explicit error.
        val signatures = modern?.takeIf { it.isNotEmpty() } ?: info.signatures
        return signatures.orEmpty().map { hex(MessageDigest.getInstance("SHA-256").digest(it.toByteArray())) }.toSet()
    }

    /** Re-check the cached bytes immediately before each installer attempt. */
    fun verifyReady(file: File, build: UpdateBuild) {
        require(file.isFile && file.canonicalFile.parentFile == File(context.cacheDir, "updates").canonicalFile) { "Downloaded APK is missing. Download it again." }
        require(file.length() == build.offer.apk.size) { "Cached APK size changed. Download it again." }
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val bytes = ByteArray(32768)
            while (true) { val n = input.read(bytes); if (n < 0) break; digest.update(bytes, 0, n) }
        }
        require(hex(digest.digest()) == build.sha256) { "Cached APK checksum changed. Installation refused." }
        validatePackage(file, build)
    }

    fun canInstall(): Boolean = Build.VERSION.SDK_INT < 26 || context.packageManager.canRequestPackageInstalls()

    /** Use the visible Activity, not Application + NEW_TASK (restricted on TV/OEM). */
    fun install(activity: android.app.Activity, file: File): Boolean {
        if (!canInstall()) {
            try {
                activity.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}")))
            } catch (missing: android.content.ActivityNotFoundException) {
                activity.startActivity(Intent(Settings.ACTION_SECURITY_SETTINGS))
            }
            return false
        }
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.update-files", file)
        try {
            activity.startActivity(ApkInstallIntents.create(uri, Intent.ACTION_INSTALL_PACKAGE))
        } catch (missing: android.content.ActivityNotFoundException) {
            // Some TV installers only expose the generic APK VIEW handler.
            activity.startActivity(ApkInstallIntents.create(uri, Intent.ACTION_VIEW))
        }
        return true
    }

    /**
     * Copies an already verified APK out of private cache into shared Downloads/TunXBox (on Q+)
     * or app-external Downloads on older Android so it survives uninstall during a downgrade.
     */
    fun exportVerifiedApkToDownloads(file: File, fileName: String): String {
        val safeName = ApkPushPolicy.sanitizeFileName(fileName)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, safeName)
                put(MediaStore.Downloads.MIME_TYPE, "application/vnd.android.package-archive")
                put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/TunXBox")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val resolver = context.contentResolver
            val itemUri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: error("Cannot create Download entry for $safeName")
            try {
                resolver.openOutputStream(itemUri)?.use { out ->
                    file.inputStream().use { input -> input.copyTo(out) }
                } ?: error("Cannot write Download stream for $safeName")
                resolver.update(
                    itemUri,
                    ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) },
                    null,
                    null,
                )
            } catch (error: Throwable) {
                runCatching { resolver.delete(itemUri, null, null) }
                throw error
            }
            return "${Environment.DIRECTORY_DOWNLOADS}/TunXBox/$safeName"
        }
        @Suppress("DEPRECATION")
        val publicDir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "TunXBox")
        val targetDir = if (publicDir.mkdirs() || publicDir.isDirectory) {
            publicDir
        } else {
            context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.filesDir
        }
        val dest = File(targetDir, safeName)
        file.inputStream().use { input ->
            dest.outputStream().use { out -> input.copyTo(out) }
        }
        return dest.absolutePath
    }

    private fun hex(bytes: ByteArray): String = bytes.joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
}
