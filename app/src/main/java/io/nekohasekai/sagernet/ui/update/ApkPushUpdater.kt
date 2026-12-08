package io.nekohasekai.sagernet.ui.update

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import android.util.Base64
import io.nekohasekai.sagernet.BuildConfig
import io.nekohasekai.sagernet.ui.diagnostics.DiagnosticUiBridge
import org.json.JSONArray
import org.json.JSONObject
import java.io.EOFException
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetAddress
import java.net.URL
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipFile

/** Pure JVM validation helpers for MCP/LAN APK push transfers. */
object ApkPushPolicy {
    const val MAX_APK_BYTES: Long = 120L * 1024L * 1024L
    const val DEFAULT_CHUNK_BYTES: Int = 512 * 1024
    private val ALLOWED_HTTPS_HOSTS = setOf(
        "github.com",
        "api.github.com",
        "release-assets.githubusercontent.com",
        "objects.githubusercontent.com",
    )

    fun sanitizeFileName(raw: String?): String {
        val base = raw?.substringAfterLast('/')?.substringAfterLast('\\')?.trim().orEmpty()
        val cleaned = base.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val withExt = if (cleaned.lowercase(Locale.ROOT).endsWith(".apk")) cleaned else "$cleaned.apk"
        return withExt.takeIf { it.length > 4 && !it.startsWith(".") } ?: "tunxbox-pushed-update.apk"
    }

    fun normalizeSha256(raw: String?): String? {
        val clean = raw?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotBlank() } ?: return null
        require(clean.matches(Regex("[0-9a-f]{64}"))) { "sha256 must be 64 hex characters" }
        return clean
    }

    fun validatePullUrl(rawUrl: String): URL {
        val parsed = URL(rawUrl.trim())
        require(parsed.userInfo == null) { "URL credentials are not allowed" }
        val host = parsed.host.orEmpty()
        require(host.isNotBlank()) { "URL host is missing" }
        val port = parsed.port
        when (parsed.protocol.lowercase(Locale.ROOT)) {
            "http" -> {
                require(port == -1 || port in 1..65535) { "Invalid HTTP port" }
                val addr = InetAddress.getByName(host)
                require(addr is Inet4Address && addr.isSiteLocalAddress && !addr.isLoopbackAddress) {
                    "HTTP APK pull is allowed only from a private LAN IPv4 address"
                }
            }
            "https" -> {
                require(port == -1 || port == 443) { "Invalid HTTPS port" }
                val isLan = runCatching {
                    val addr = InetAddress.getByName(host)
                    addr is Inet4Address && addr.isSiteLocalAddress && !addr.isLoopbackAddress
                }.getOrDefault(false)
                require(isLan || host.lowercase(Locale.ROOT) in ALLOWED_HTTPS_HOSTS) {
                    "HTTPS APK pull requires a trusted GitHub release host or private LAN host"
                }
            }
            else -> throw IllegalArgumentException("Unsupported APK download scheme: ${parsed.protocol}")
        }
        return parsed
    }
}

/**
 * Handles verified APK transfer over local MCP/LAN from a smartphone or workstation, verifies
 * package ID, native ABIs, SHA-256 checksum, and matching release signing certificate, then
 * hands the APK to Android's system package installer inside the foreground Activity.
 */
object ApkPushUpdater {
    private const val STALE_MS = 2L * 3_600_000L

    private class StagingSession(
        val id: String,
        val targetFileName: String,
        val partFile: File,
        val expectedSize: Long,
        var expectedSha256: String?,
        val digest: MessageDigest = MessageDigest.getInstance("SHA-256"),
        var bytesWritten: Long = 0L,
        val createdAtMs: Long = System.currentTimeMillis(),
    )

    private val sessions = ConcurrentHashMap<String, StagingSession>()

    fun updatesDir(context: Context): File =
        File(context.applicationContext.cacheDir, "updates").apply { mkdirs() }

    fun handleInstallIntent(activity: android.app.Activity, intent: android.content.Intent?): Boolean {
        val path = intent?.getStringExtra(DiagnosticUiBridge.EXTRA_MCP_INSTALL_APK_PATH) ?: return false
        intent.removeExtra(DiagnosticUiBridge.EXTRA_MCP_INSTALL_APK_PATH)
        val file = File(path)
        val allowed = runCatching {
            file.isFile && file.canonicalFile.parentFile == updatesDir(activity).canonicalFile
        }.getOrDefault(false)
        if (!allowed) return false
        return GitHubUpdater(activity).install(activity, file)
    }

    fun status(context: Context): JSONObject {
        val dir = updatesDir(context)
        val ready = JSONArray()
        dir.listFiles()?.sortedByDescending { it.lastModified() }?.take(10)?.forEach { f ->
            if (f.isFile && f.name.endsWith(".apk")) {
                ready.put(
                    JSONObject()
                        .put("name", f.name)
                        .put("sizeBytes", f.length())
                        .put("modifiedAtMs", f.lastModified()),
                )
            }
        }
        return JSONObject()
            .put("versionName", BuildConfig.VERSION_NAME)
            .put("versionCode", BuildConfig.VERSION_CODE)
            .put("applicationId", context.packageName)
            .put("supportedAbis", JSONArray(Build.SUPPORTED_ABIS.toList()))
            .put("canRequestPackageInstalls", GitHubUpdater(context.applicationContext).canInstall())
            .put("chunkSizeBytes", ApkPushPolicy.DEFAULT_CHUNK_BYTES)
            .put("maxApkBytes", ApkPushPolicy.MAX_APK_BYTES)
            .put("rawUploadPath", "/api/v1/update/apk")
            .put("readyApks", ready)
            .put("activeSessions", sessions.size)
    }

    fun startSession(
        context: Context,
        fileName: String?,
        totalSize: Long,
        expectedSha256: String?,
    ): JSONObject {
        val appContext = context.applicationContext
        cleanupStale(appContext)
        if (totalSize > 0) {
            require(totalSize <= ApkPushPolicy.MAX_APK_BYTES) { "APK exceeds ${ApkPushPolicy.MAX_APK_BYTES} byte limit" }
        }
        val normalizedSha = ApkPushPolicy.normalizeSha256(expectedSha256)
        val safeName = ApkPushPolicy.sanitizeFileName(fileName)
        val sessionId = UUID.randomUUID().toString()
        val partFile = File(updatesDir(appContext), "mcp-staging-$sessionId.apk.part")
        if (partFile.exists()) partFile.delete()
        partFile.createNewFile()
        sessions[sessionId] = StagingSession(
            id = sessionId,
            targetFileName = safeName,
            partFile = partFile,
            expectedSize = totalSize,
            expectedSha256 = normalizedSha,
        )
        return JSONObject()
            .put("session_id", sessionId)
            .put("file_name", safeName)
            .put("chunk_size_bytes", ApkPushPolicy.DEFAULT_CHUNK_BYTES)
            .put("raw_upload_path", "/api/v1/update/apk")
    }

    fun appendChunk(
        sessionId: String,
        chunkBase64: String,
        offset: Long,
    ): JSONObject {
        val session = sessions[sessionId] ?: error("Upload session not found: $sessionId")
        val bytes = Base64.decode(chunkBase64, Base64.DEFAULT)
        require(bytes.isNotEmpty()) { "Decoded chunk is empty" }
        synchronized(session) {
            if (offset >= 0L) {
                require(offset == session.bytesWritten) {
                    "Unexpected chunk offset $offset (expected ${session.bytesWritten})"
                }
            }
            require(session.bytesWritten + bytes.size <= ApkPushPolicy.MAX_APK_BYTES) {
                "Uploaded APK exceeds ${ApkPushPolicy.MAX_APK_BYTES} byte limit"
            }
            FileOutputStream(session.partFile, true).use { out ->
                out.write(bytes)
            }
            session.digest.update(bytes)
            session.bytesWritten += bytes.size
            return JSONObject()
                .put("session_id", sessionId)
                .put("bytes_written", session.bytesWritten)
                .put("expected_size", session.expectedSize)
        }
    }

    fun finishSession(
        context: Context,
        sessionId: String,
        expectedSha256: String?,
        install: Boolean,
    ): JSONObject {
        val appContext = context.applicationContext
        val session = sessions.remove(sessionId) ?: error("Upload session not found: $sessionId")
        val normalizedFinishSha = ApkPushPolicy.normalizeSha256(expectedSha256)
        val actualSha = synchronized(session) {
            require(session.bytesWritten > 0L && session.partFile.isFile) { "No APK bytes uploaded" }
            if (session.expectedSize > 0L) {
                require(session.bytesWritten == session.expectedSize) {
                    "Size mismatch: uploaded ${session.bytesWritten}, expected ${session.expectedSize}"
                }
            }
            val sha = hex(session.digest.digest())
            val expected = normalizedFinishSha ?: session.expectedSha256
            if (expected != null) {
                require(sha == expected) { "SHA-256 mismatch: got $sha, expected $expected" }
            }
            sha
        }
        return finalizeAndVerify(appContext, session.partFile, session.targetFileName, actualSha, install)
    }

    fun receiveRawStream(
        context: Context,
        input: InputStream,
        contentLength: Long,
        fileName: String?,
        expectedSha256: String?,
        install: Boolean,
    ): JSONObject {
        val appContext = context.applicationContext
        cleanupStale(appContext)
        require(contentLength in 1L..ApkPushPolicy.MAX_APK_BYTES) {
            "Content-Length must be between 1 and ${ApkPushPolicy.MAX_APK_BYTES}"
        }
        val expectedSha = ApkPushPolicy.normalizeSha256(expectedSha256)
        val safeName = ApkPushPolicy.sanitizeFileName(fileName)
        val partFile = File(updatesDir(appContext), "mcp-raw-${UUID.randomUUID()}.apk.part")
        val actualSha = try {
            val digest = MessageDigest.getInstance("SHA-256")
            var remaining = contentLength
            val buf = ByteArray(32768)
            FileOutputStream(partFile, false).use { out ->
                while (remaining > 0L) {
                    val toRead = minOf(buf.size.toLong(), remaining).toInt()
                    val n = input.read(buf, 0, toRead)
                    if (n < 0) throw EOFException("Incomplete APK upload body")
                    if (n == 0) continue
                    out.write(buf, 0, n)
                    digest.update(buf, 0, n)
                    remaining -= n
                }
            }
            hex(digest.digest())
        } catch (t: Throwable) {
            partFile.delete()
            throw t
        }
        if (expectedSha != null && actualSha != expectedSha) {
            partFile.delete()
            error("SHA-256 mismatch: got $actualSha, expected $expectedSha")
        }
        return finalizeAndVerify(appContext, partFile, safeName, actualSha, install)
    }

    fun pullFromUrl(
        context: Context,
        rawUrl: String,
        expectedSha256: String?,
        install: Boolean,
    ): JSONObject {
        val appContext = context.applicationContext
        cleanupStale(appContext)
        val expectedSha = ApkPushPolicy.normalizeSha256(expectedSha256)
        var currentUrl = ApkPushPolicy.validatePullUrl(rawUrl)
        var conn: HttpURLConnection? = null
        try {
            repeat(6) {
                val c = currentUrl.openConnection() as HttpURLConnection
                c.connectTimeout = 15_000
                c.readTimeout = 60_000
                c.instanceFollowRedirects = false
                c.setRequestProperty("User-Agent", "TunXBox/${BuildConfig.VERSION_NAME}")
                c.setRequestProperty("Accept-Encoding", "identity")
                val code = c.responseCode
                if (code in listOf(301, 302, 303, 307, 308)) {
                    val loc = c.getHeaderField("Location").orEmpty()
                    c.disconnect()
                    require(loc.isNotBlank()) { "Empty redirect target" }
                    currentUrl = ApkPushPolicy.validatePullUrl(URL(currentUrl, loc).toString())
                } else {
                    require(code == 200) { "APK download returned HTTP $code" }
                    conn = c
                    return@repeat
                }
            }
            val activeConn = conn ?: error("Too many redirects while pulling APK")
            val fileName = ApkPushPolicy.sanitizeFileName(currentUrl.path.substringAfterLast('/'))
            val partFile = File(updatesDir(appContext), "mcp-pull-${UUID.randomUUID()}.apk.part")
            val actualSha = try {
                val digest = MessageDigest.getInstance("SHA-256")
                var total = 0L
                val buf = ByteArray(32768)
                activeConn.inputStream.use { stream ->
                    FileOutputStream(partFile, false).use { out ->
                        while (true) {
                            val n = stream.read(buf)
                            if (n < 0) break
                            if (n == 0) continue
                            total += n
                            require(total <= ApkPushPolicy.MAX_APK_BYTES) {
                                "Downloaded APK exceeds ${ApkPushPolicy.MAX_APK_BYTES} byte limit"
                            }
                            out.write(buf, 0, n)
                            digest.update(buf, 0, n)
                        }
                    }
                }
                require(total > 0L) { "Downloaded APK is empty" }
                hex(digest.digest())
            } catch (t: Throwable) {
                partFile.delete()
                throw t
            }
            if (expectedSha != null && actualSha != expectedSha) {
                partFile.delete()
                error("SHA-256 mismatch: got $actualSha, expected $expectedSha")
            }
            return finalizeAndVerify(appContext, partFile, fileName, actualSha, install)
        } finally {
            conn?.disconnect()
        }
    }

    @Suppress("DEPRECATION")
    private fun finalizeAndVerify(
        appContext: Context,
        partFile: File,
        targetName: String,
        sha256Hex: String,
        install: Boolean,
    ): JSONObject {
        try {
            val pm = appContext.packageManager
            val flags = if (Build.VERSION.SDK_INT >= 28) {
                PackageManager.GET_SIGNING_CERTIFICATES or PackageManager.GET_SIGNATURES
            } else {
                PackageManager.GET_SIGNATURES
            }
            val archive = pm.getPackageArchiveInfo(partFile.absolutePath, flags)
                ?: error("Transferred file is not a valid Android APK")
            require(archive.packageName == appContext.packageName) {
                "Package ID mismatch: ${archive.packageName} != ${appContext.packageName}"
            }
            val minSdk = if (Build.VERSION.SDK_INT >= 24) archive.applicationInfo?.minSdkVersion ?: 1 else 1
            require(minSdk <= Build.VERSION.SDK_INT) {
                "APK minSdk=$minSdk exceeds device SDK ${Build.VERSION.SDK_INT}"
            }
            val nativeAbis = ZipFile(partFile).use { zip ->
                zip.entries().asSequence()
                    .map { it.name }
                    .filter { it.startsWith("lib/") && it.endsWith(".so") }
                    .mapNotNull { it.split('/').getOrNull(1) }
                    .toSet()
            }
            if (nativeAbis.isNotEmpty()) {
                require(nativeAbis.any { it in Build.SUPPORTED_ABIS }) {
                    "APK ABIs $nativeAbis incompatible with device ABIs ${Build.SUPPORTED_ABIS.toList()}"
                }
            }
            val installedSigners = GitHubUpdater(appContext).installedSignatures()
            val archiveSigners = extractSigners(archive)
            require(installedSigners.isNotEmpty() && archiveSigners == installedSigners) {
                "APK signing certificate does not match installed TunXBox certificate"
            }

            val dir = updatesDir(appContext)
            val readyFile = File(dir, targetName)
            if (readyFile.exists()) readyFile.delete()
            check(partFile.renameTo(readyFile)) { "Failed to finalize staged APK into ${readyFile.name}" }

            val archiveVersionCode = if (Build.VERSION.SDK_INT >= 28) archive.longVersionCode else archive.versionCode.toLong()
            val archiveVersionName = archive.versionName.orEmpty()
            val canInstall = GitHubUpdater(appContext).canInstall()
            var installerLaunched = false
            if (install) {
                UpdateReceipt.expect(appContext, archiveVersionCode)
                installerLaunched = runCatching {
                    DiagnosticUiBridge.launchApkInstaller(readyFile)
                }.onFailure {
                    UpdateReceipt.clearExpected(appContext)
                }.getOrDefault(false)
            }
            return JSONObject()
                .put("verified", true)
                .put("fileName", readyFile.name)
                .put("sizeBytes", readyFile.length())
                .put("sha256", sha256Hex)
                .put("versionCode", archiveVersionCode)
                .put("versionName", archiveVersionName)
                .put("abis", JSONArray(nativeAbis.toList()))
                .put("canRequestPackageInstalls", canInstall)
                .put("installerLaunched", installerLaunched)
        } catch (t: Throwable) {
            partFile.delete()
            throw t
        }
    }

    @Suppress("DEPRECATION")
    private fun extractSigners(info: PackageInfo): Set<String> {
        val modern = if (Build.VERSION.SDK_INT >= 28) info.signingInfo?.apkContentsSigners else null
        val signatures = modern?.takeIf { it.isNotEmpty() } ?: info.signatures
        return signatures.orEmpty().map {
            hex(MessageDigest.getInstance("SHA-256").digest(it.toByteArray()))
        }.toSet()
    }

    private fun cleanupStale(context: Context) {
        val now = System.currentTimeMillis()
        sessions.entries.removeIf { (id, s) ->
            if (now - s.createdAtMs > STALE_MS) {
                runCatching { s.partFile.delete() }
                true
            } else {
                false
            }
        }
        updatesDir(context).listFiles()?.forEach { f ->
            if (f.name.endsWith(".part") && now - f.lastModified() > STALE_MS) {
                runCatching { f.delete() }
            }
        }
    }

    private fun hex(bytes: ByteArray): String =
        bytes.joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
}
