package io.nekohasekai.sagernet.ui.diagnostics

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.SystemClock
import io.nekohasekai.sagernet.Key
import io.nekohasekai.sagernet.bg.GuardedProcessPool
import io.nekohasekai.sagernet.bg.proto.BoxInstance
import io.nekohasekai.sagernet.bg.proto.SpeedTestInstance
import io.nekohasekai.sagernet.bg.proto.UrlTest
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.ProfileManager
import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.database.SagerDatabase
import io.nekohasekai.sagernet.fmt.buildConfig
import io.nekohasekai.sagernet.fmt.hysteria.HysteriaBean
import io.nekohasekai.sagernet.fmt.v2ray.StandardV2RayBean
import io.nekohasekai.sagernet.group.BoundedConnectionCheck
import io.nekohasekai.sagernet.group.ConnectionTestResult
import io.nekohasekai.sagernet.group.SubscriptionFailureCategory
import io.nekohasekai.sagernet.ktx.Logs
import io.nekohasekai.sagernet.byedpi.ByeDpiPresets
import io.nekohasekai.sagernet.byedpi.ByeDpiProfileStore
import io.nekohasekai.sagernet.ui.tv.ProfileQualityStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import libcore.Libcore
import moe.matsuri.nb4a.net.LocalResolverImpl
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.util.Collections
import java.util.concurrent.TimeUnit
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * Sandboxed, allowlisted on-device diagnostic runner invoked from TunXBox MCP (`run_diagnostic_sandbox`).
 * Runs safe JVM/socket/process diagnostics (including ephemeral `libbyedpi.so` benchmarks and isolated
 * HTTP/TLS/DNS probes) without exposing arbitrary shell execution or sensitive profile credentials.
 */
object DiagnosticSandboxRunner {

    val sharedProbeLock = Any()

    fun probeUrlsOverProfile(
        entity: ProxyEntity,
        urls: List<String>,
        timeoutMs: Int = 5_000,
        maxReadBytes: Int = 1024,
        captureBodyPreview: Int = 512,
        byeDpiOverride: String? = null,
    ): List<JSONObject> = synchronized(sharedProbeLock) {
        runBlocking(Dispatchers.IO) {
            val socksPort = reserveLoopbackPort()
            val instance = IsolatedHttpProbeInstance(entity, socksPort, byeDpiOverride)
            try {
                withTimeout(timeoutMs.toLong() * urls.size.coerceAtLeast(1) + 4_000L) {
                    instance.init()
                    instance.launch()
                    if (instance.processes.processCount > 0) delay(350)
                    val proxy = Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", socksPort))
                    urls.map { urlStr ->
                        executeHttpProbe(
                            urlStr = urlStr,
                            proxy = proxy,
                            timeoutMs = timeoutMs,
                            maxReadBytes = maxReadBytes,
                            captureBodyPreview = captureBodyPreview,
                        ).put("via", "isolated_profile").put("profileId", entity.id)
                    }
                }
            } catch (t: Throwable) {
                urls.map { urlStr ->
                    JSONObject()
                        .put("action", "url_probe")
                        .put("via", "isolated_profile")
                        .put("profileId", entity.id)
                        .put("url", urlStr)
                        .put("ok", false)
                        .put("category", SubscriptionFailureCategory.fromThrowable(t).code)
                        .put("error", DiagnosticLogRedactor.redactLine("${t.javaClass.simpleName}: ${t.message.orEmpty()}"))
                }
            } finally {
                runCatching { instance.close() }
            }
        }
    }

    fun execute(context: Context, args: JSONObject, probeLock: Any = sharedProbeLock): JSONObject {
        val action = DiagnosticSandboxPolicy.normalizeAction(args.optString("action", "runtime_env"))
        return when (action) {
            "runtime_env" -> runtimeEnv(context)
            "dns_lookup" -> dnsLookup(args)
            "tcp_tls_probe" -> tcpTlsProbe(args)
            "url_probe" -> urlProbe(args, probeLock)
            "byedpi_probe" -> byeDpiProbe(context, args)
            "inspect_built_config" -> inspectBuiltConfig(args)
            "protocol_matrix_benchmark" -> protocolMatrixBenchmark(args, probeLock)
            "ip_leak_check" -> ipLeakCheck(context, args, probeLock)
            else -> error("Unsupported sandbox action: $action")
        }
    }

    private fun runtimeEnv(context: Context): JSONObject {
        val rt = Runtime.getRuntime()
        val nativeDir = File(context.applicationInfo.nativeLibraryDir)
        val libs = JSONArray()
        nativeDir.listFiles()?.sortedBy { it.name }?.forEach { file ->
            libs.put(
                JSONObject()
                    .put("name", file.name)
                    .put("sizeBytes", file.length())
                    .put("canExecute", file.canExecute()),
            )
        }
        val fdCount = runCatching { File("/proc/self/fd").list()?.size ?: -1 }.getOrDefault(-1)
        val protectExists = File(context.noBackupFilesDir, "protect_path").exists()
        val nekoLog = File(context.cacheDir, "neko.log")

        val networkObj = JSONObject()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            runCatching {
                val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                val active = cm?.activeNetwork
                val lp = if (active != null) cm.getLinkProperties(active) else null
                val caps = if (active != null) cm.getNetworkCapabilities(active) else null
                val transports = JSONArray()
                if (caps != null) {
                    if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) transports.put("WIFI")
                    if (caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) transports.put("ETHERNET")
                    if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) transports.put("CELLULAR")
                    if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) transports.put("VPN")
                }
                networkObj
                    .put("interfaceName", lp?.interfaceName ?: JSONObject.NULL)
                    .put("dnsServerCount", lp?.dnsServers?.size ?: 0)
                    .put("hasV4Dns", lp?.dnsServers?.any { it is Inet4Address } == true)
                    .put("hasV6Dns", lp?.dnsServers?.any { it is Inet6Address } == true)
                    .put("validated", caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true)
                    .put("internet", caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true)
                    .put("transports", transports)
            }
        }

        return JSONObject()
            .put("action", "runtime_env")
            .put("manufacturer", Build.MANUFACTURER)
            .put("model", Build.MODEL)
            .put("device", Build.DEVICE)
            .put("sdkInt", Build.VERSION.SDK_INT)
            .put("supportedAbis", JSONArray(Build.SUPPORTED_ABIS.toList()))
            .put("availableProcessors", rt.availableProcessors())
            .put("heapUsedBytes", rt.totalMemory() - rt.freeMemory())
            .put("heapMaxBytes", rt.maxMemory())
            .put("openFdCount", fdCount)
            .put("protectPathExists", protectExists)
            .put("nekoLogBytes", if (nekoLog.exists()) nekoLog.length() else 0L)
            .put("logLevel", DataStore.logLevel)
            .put("ipv6Mode", DataStore.ipv6Mode)
            .put("serviceState", DataStore.serviceState.name)
            .put("nativeLibraries", libs)
            .put("network", networkObj)
    }

    private fun dnsLookup(args: JSONObject): JSONObject {
        val host = DiagnosticSandboxPolicy.sanitizeProbeHost(args.optString("host"))
        val timeoutMs = args.optInt("timeout_ms", 3_000).coerceIn(500, 15_000)
        val started = SystemClock.elapsedRealtime()
        return try {
            val addrs = runBlocking(Dispatchers.IO) {
                withTimeout(timeoutMs.toLong()) {
                    InetAddress.getAllByName(host).toList()
                }
            }
            val ipv4 = JSONArray()
            val ipv6 = JSONArray()
            addrs.forEach { a ->
                when (a) {
                    is Inet4Address -> ipv4.put(a.hostAddress)
                    is Inet6Address -> ipv6.put(a.hostAddress)
                }
            }
            JSONObject()
                .put("action", "dns_lookup")
                .put("host", host)
                .put("ok", addrs.isNotEmpty())
                .put("elapsedMs", (SystemClock.elapsedRealtime() - started).coerceAtLeast(1L))
                .put("ipv4", ipv4)
                .put("ipv6", ipv6)
        } catch (t: Throwable) {
            JSONObject()
                .put("action", "dns_lookup")
                .put("host", host)
                .put("ok", false)
                .put("elapsedMs", (SystemClock.elapsedRealtime() - started).coerceAtLeast(1L))
                .put("category", SubscriptionFailureCategory.fromThrowable(t).code)
                .put("error", DiagnosticLogRedactor.redactLine("${t.javaClass.simpleName}: ${t.message.orEmpty()}"))
        }
    }

    private fun tcpTlsProbe(args: JSONObject): JSONObject {
        val host = DiagnosticSandboxPolicy.sanitizeProbeHost(args.optString("host"))
        val port = args.optInt("port", 443).coerceIn(1, 65535)
        val useTls = args.optBoolean("tls", port == 443)
        val sni = args.optString("sni", "").trim().takeIf { it.isNotBlank() }?.let {
            DiagnosticSandboxPolicy.sanitizeProbeHost(it)
        } ?: host
        val timeoutMs = args.optInt("timeout_ms", 4_000).coerceIn(500, 15_000)
        val socksPort = args.optInt("via_socks_port", 0).takeIf { it in 1..65535 }
        val alpnList = args.optString("alpn", "")
            .split(",")
            .map { it.trim() }
            .filter { it.isNotEmpty() }

        return runBlocking(Dispatchers.IO) {
            val out = JSONObject()
                .put("action", "tcp_tls_probe")
                .put("host", host)
                .put("port", port)
                .put("tls", useTls)
                .put("sni", sni)
            if (socksPort != null) out.put("viaSocksPort", socksPort)

            var rawSocket: Socket? = null
            var sslSocket: SSLSocket? = null
            try {
                val t0 = SystemClock.elapsedRealtime()
                val sock = if (socksPort != null) {
                    Socket(Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", socksPort))).apply {
                        soTimeout = timeoutMs
                        connect(InetSocketAddress.createUnresolved(host, port), timeoutMs)
                    }
                } else {
                    val addrs = withTimeout(timeoutMs.toLong()) { InetAddress.getAllByName(host) }
                    out.put("resolvedIps", JSONArray(addrs.mapNotNull { it.hostAddress }))
                    val targetIp = addrs.firstOrNull { it is Inet4Address } ?: addrs.first()
                    Socket().apply {
                        soTimeout = timeoutMs
                        connect(InetSocketAddress(targetIp, port), timeoutMs)
                    }
                }
                rawSocket = sock
                val tcpMs = (SystemClock.elapsedRealtime() - t0).coerceAtLeast(1L)
                out.put("tcpOk", true).put("tcpConnectMs", tcpMs)

                if (useTls) {
                    val t1 = SystemClock.elapsedRealtime()
                    val sf = SSLSocketFactory.getDefault() as SSLSocketFactory
                    val tls = (sf.createSocket(sock, sni, port, true) as SSLSocket).apply {
                        soTimeout = timeoutMs
                        if (alpnList.isNotEmpty() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                            sslParameters = sslParameters.apply {
                                applicationProtocols = alpnList.toTypedArray()
                            }
                        }
                    }
                    sslSocket = tls
                    tls.startHandshake()
                    val tlsMs = (SystemClock.elapsedRealtime() - t1).coerceAtLeast(1L)
                    val sess = tls.session
                    out.put("tlsOk", true)
                        .put("tlsHandshakeMs", tlsMs)
                        .put("tlsProtocol", sess.protocol)
                        .put("cipherSuite", sess.cipherSuite)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        out.put("negotiatedAlpn", tls.applicationProtocol ?: "")
                    }
                    runCatching { sess.peerCertificates.firstOrNull() as? java.security.cert.X509Certificate }
                        .getOrNull()
                        ?.let { cert ->
                            out.put("certSubject", cert.subjectX500Principal.name)
                            out.put("certIssuer", cert.issuerX500Principal.name)
                        }
                }
                out.put("ok", true)
            } catch (t: Throwable) {
                out.put("ok", false)
                    .put("category", SubscriptionFailureCategory.fromThrowable(t).code)
                    .put("error", DiagnosticLogRedactor.redactLine("${t.javaClass.simpleName}: ${t.message.orEmpty()}"))
            } finally {
                runCatching { sslSocket?.close() }
                runCatching { rawSocket?.close() }
            }
            out
        }
    }

    private fun urlProbe(args: JSONObject, probeLock: Any): JSONObject {
        val urlStr = DiagnosticSandboxPolicy.sanitizeProbeUrl(args.optString("url", "").ifBlank { DataStore.connectionTestURL })
        val timeoutMs = args.optInt("timeout_ms", 4_500).coerceIn(500, 15_000)
        val readBodyBytes = args.optInt("read_body_bytes", 512).coerceIn(0, 2048)
        val measureSpeed = args.optBoolean("measure_speed", false)
        val maxDownloadBytes = if (measureSpeed) args.optInt("max_bytes", 262_144).coerceIn(1024, 1_048_576) else readBodyBytes
        val profileId = args.optLong("profile_id", -1L).takeIf { it > 0 }
        val explicitSocksPort = args.optInt("socks_port", 0).takeIf { it in 1..65535 }
        val via = args.optString("via", "").trim().lowercase().ifBlank {
            when {
                profileId != null -> "isolated_profile"
                explicitSocksPort != null -> "socks_port"
                else -> "direct"
            }
        }
        val byeDpiOverride = args.optString("bye_dpi_preset", "").takeIf { it.isNotBlank() }

        if (profileId != null) {
            val entity = ProfileManager.getProfile(profileId) ?: error("Profile not found: $profileId")
            return synchronized(probeLock) {
                runBlocking(Dispatchers.IO) {
                    val socksPort = reserveLoopbackPort()
                    val instance = IsolatedHttpProbeInstance(entity, socksPort, byeDpiOverride)
                    try {
                        withTimeout(timeoutMs.toLong() + 2_000L) {
                            instance.init()
                            instance.launch()
                            if (instance.processes.processCount > 0) delay(350)
                            executeHttpProbe(
                                urlStr = urlStr,
                                proxy = Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", socksPort)),
                                timeoutMs = timeoutMs,
                                maxReadBytes = maxDownloadBytes,
                                captureBodyPreview = readBodyBytes,
                            ).put("via", "isolated_profile").put("profileId", profileId)
                        }
                    } catch (t: Throwable) {
                        JSONObject()
                            .put("action", "url_probe")
                            .put("via", "isolated_profile")
                            .put("profileId", profileId)
                            .put("url", urlStr)
                            .put("ok", false)
                            .put("category", SubscriptionFailureCategory.fromThrowable(t).code)
                            .put("error", DiagnosticLogRedactor.redactLine("${t.javaClass.simpleName}: ${t.message.orEmpty()}"))
                    } finally {
                        runCatching { instance.close() }
                    }
                }
            }
        }

        val proxy = when (via) {
            "active_tunnel" -> {
                require(DataStore.serviceState.connected) { "VPN tunnel is not connected" }
                val hasMixedInbound = DataStore.serviceMode != Key.MODE_VPN ||
                    !DataStore.ruProtection ||
                    DataStore.allowAccess ||
                    DataStore.appendHttpProxy
                if (hasMixedInbound) {
                    Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", DataStore.mixedPort))
                } else {
                    Proxy.NO_PROXY
                }
            }
            "socks_port" -> {
                val p = explicitSocksPort ?: error("socks_port is required for via=socks_port")
                Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", p))
            }
            "direct" -> Proxy.NO_PROXY
            else -> error("Unsupported via mode: $via (expected direct, active_tunnel, socks_port)")
        }

        return runBlocking(Dispatchers.IO) {
            executeHttpProbe(
                urlStr = urlStr,
                proxy = proxy,
                timeoutMs = timeoutMs,
                maxReadBytes = maxDownloadBytes,
                captureBodyPreview = readBodyBytes,
            ).put("via", via)
        }
    }

    private fun byeDpiProbe(context: Context, args: JSONObject): JSONObject {
        val exe = File(context.applicationInfo.nativeLibraryDir, "libbyedpi.so")
        check(exe.exists() && exe.canExecute()) { "libbyedpi.so unavailable at ${exe.absolutePath}" }

        val presetId = args.optString("preset_id", "").trim().takeIf { it.isNotBlank() }
        val customArgs = mutableListOf<String>()
        args.optJSONArray("args")?.let { arr ->
            for (i in 0 until arr.length()) {
                customArgs.add(arr.getString(i))
            }
        }
        val baseArgs = when {
            customArgs.isNotEmpty() -> DiagnosticSandboxPolicy.validateByeDpiArgs(customArgs)
            presetId != null -> {
                ByeDpiPresets.findPreset(presetId)?.args
                    ?: error("Unknown ByeDPI preset_id: $presetId")
            }
            else -> ByeDpiPresets.defaultStandalonePreset().args
        }

        val probeUrls = mutableListOf<String>()
        args.optJSONArray("urls")?.let { arr ->
            require(arr.length() <= 6) { "At most 6 urls allowed per byedpi_probe" }
            for (i in 0 until arr.length()) {
                probeUrls.add(DiagnosticSandboxPolicy.sanitizeProbeUrl(arr.getString(i)))
            }
        }
        if (probeUrls.isEmpty()) {
            probeUrls.addAll(
                listOf(
                    "http://cp.cloudflare.com/generate_204",
                    "http://www.gstatic.com/generate_204",
                    "https://cp.cloudflare.com/generate_204",
                    "https://www.youtube.com/generate_204",
                ),
            )
        }
        val timeoutMs = args.optInt("timeout_ms", 4_000).coerceIn(500, 12_000)
        val useProtect = DataStore.serviceState.started && File(context.noBackupFilesDir, "protect_path").exists()
        val socksPort = reserveLoopbackPort()

        val cmd = mutableListOf(
            exe.absolutePath,
            "-i", "127.0.0.1",
            "-p", socksPort.toString(),
        )
        if (useProtect) {
            cmd.add("--protect-path")
            cmd.add("protect_path")
        }
        cmd.add("-x")
        cmd.add("1")
        cmd.addAll(baseArgs)

        val logLines = Collections.synchronizedList(mutableListOf<String>())
        var proc: Process? = null
        var readerThread: Thread? = null

        return runBlocking(Dispatchers.IO) {
            try {
                proc = ProcessBuilder(cmd).directory(context.noBackupFilesDir).apply {
                    redirectErrorStream(true)
                }.start()
                val p = proc!!
                readerThread = Thread {
                    runCatching {
                        p.inputStream.bufferedReader().forEachLine { line ->
                            if (logLines.size < 120) {
                                logLines.add(DiagnosticLogRedactor.redactLine(line))
                            }
                        }
                    }
                }.apply {
                    isDaemon = true
                    start()
                }
                delay(300)

                val shimPort = reserveLoopbackPort()
                val shimServer = ServerSocket(shimPort, 16, InetAddress.getByName("127.0.0.1"))
                val shimThread = Thread {
                    while (!shimServer.isClosed) {
                        val client = runCatching { shimServer.accept() }.getOrNull() ?: break
                        Thread {
                            handleSocksDirectResolveRelay(context, client, socksPort)
                        }.apply {
                            isDaemon = true
                            start()
                        }
                    }
                }.apply {
                    isDaemon = true
                    start()
                }
                try {
                    val proxy = Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", shimPort))
                    val results = JSONArray()
                    for (u in probeUrls) {
                        val res = executeHttpProbe(
                            urlStr = u,
                            proxy = proxy,
                            timeoutMs = timeoutMs,
                            maxReadBytes = 256,
                            captureBodyPreview = 128,
                        )
                        results.put(res)
                    }

                    JSONObject()
                        .put("action", "byedpi_probe")
                        .put("presetId", presetId ?: JSONObject.NULL)
                        .put("args", JSONArray(baseArgs))
                        .put("useProtectPath", useProtect)
                        .put("results", results)
                        .put("byeDpiLogs", JSONArray(logLines.toList()))
                } finally {
                    runCatching { shimServer.close() }
                    runCatching { shimThread.join(200) }
                }
            } finally {
                runCatching { proc?.destroy() }
                runCatching {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        if (proc?.waitFor(400, TimeUnit.MILLISECONDS) == false) proc?.destroyForcibly()
                    } else {
                        proc?.destroy()
                    }
                }
                runCatching { readerThread?.join(200) }
            }
        }
    }

    private fun inspectBuiltConfig(args: JSONObject): JSONObject {
        val pid = args.optLong("profile_id", -1L)
        require(pid > 0) { "profile_id must be positive" }
        val forTest = args.optBoolean("for_test", false)
        val byeDpiOverride = args.optString("bye_dpi_preset", "").takeIf { it.isNotBlank() }
        val entity = ProfileManager.getProfile(pid) ?: error("Profile not found: $pid")
        val built = buildConfig(entity, forTest = forTest, byeDpiOverridePresetId = byeDpiOverride)
        val redacted = DiagnosticSandboxPolicy.redactBuiltConfigJson(built.config)
        val services = JSONArray()
        built.byeDpiServices.forEach { spec ->
            services.put(
                JSONObject()
                    .put("port", spec.port)
                    .put("presetId", spec.presetId)
                    .put("args", JSONArray(spec.args)),
            )
        }
        return JSONObject()
            .put("action", "inspect_built_config")
            .put("profileId", pid)
            .put("forTest", forTest)
            .put("byeDpiServices", services)
            .put("config", redacted)
    }

    private fun protocolMatrixBenchmark(args: JSONObject, probeLock: Any): JSONObject {
        val requestedIds = mutableListOf<Long>()
        args.optJSONArray("profile_ids")?.let { arr ->
            for (i in 0 until arr.length()) {
                val id = arr.optLong(i, -1L)
                if (id > 0) requestedIds.add(id)
            }
        }
        val measureSpeed = args.optBoolean("measure_speed", false)
        val candidates: List<ProxyEntity> = runBlocking(Dispatchers.IO) {
            if (requestedIds.isNotEmpty()) {
                requestedIds.distinct().take(12).mapNotNull { ProfileManager.getProfile(it) }
            } else {
                val all = SagerDatabase.proxyDao.getAll()
                val picked = LinkedHashMap<String, ProxyEntity>()
                for (entity in all) {
                    val bean = runCatching { entity.requireBean() }.getOrNull()
                    val v2 = bean as? StandardV2RayBean
                    val hy = bean as? HysteriaBean
                    val key = "${entity.type}:${v2?.type ?: hy?.protocol ?: ""}:${v2?.security ?: ""}:${ByeDpiPresets.isStandaloneByeDpiBean(bean)}"
                    if (!picked.containsKey(key)) {
                        picked[key] = entity
                        if (picked.size >= 12) break
                    }
                }
                picked.values.toList()
            }
        }

        val rows = JSONArray()
        for (entity in candidates) {
            val bean = runCatching { entity.requireBean() }.getOrNull()
            val v2 = bean as? StandardV2RayBean
            val effectiveByeDpi = ByeDpiProfileStore.resolveEffectivePreset(entity, bean)?.id
            var available = false
            var latencyMs = -1
            var speedBps = 0L
            var category = "UNKNOWN"
            synchronized(probeLock) {
                runBlocking(Dispatchers.IO) {
                    val result = BoundedConnectionCheck.shared.check(entity.id) {
                        val startedAt = System.currentTimeMillis()
                        try {
                            val elapsed = runBlocking { UrlTest().doTest(entity) }
                            ConnectionTestResult(entity.id, startedAt, elapsed)
                        } catch (t: Throwable) {
                            ConnectionTestResult(entity.id, startedAt, -1, SubscriptionFailureCategory.fromThrowable(t))
                        }
                    }
                    available = result.available
                    latencyMs = result.elapsedMs
                    category = result.category?.code ?: if (available) "OK" else "SUB_UNKNOWN"
                    if (available && measureSpeed) {
                        val sp = runCatching { SpeedTestInstance(entity).measure() }.getOrNull()
                        if (sp != null) speedBps = sp.bytesPerSecond
                    }
                }
            }
            ProfileQualityStore.recordProbeResult(
                profileId = entity.id,
                available = available,
                latencyMs = latencyMs,
                failureCategory = if (available) null else category,
            )
            if (speedBps > 0L) {
                ProfileQualityStore.recordBandwidth(entity.id, speedBps, 0L, 0L, 0L)
            }
            rows.put(
                JSONObject()
                    .put("profileId", entity.id)
                    .put("name", entity.displayName())
                    .put("type", entity.displayType())
                    .put("transport", v2?.type ?: JSONObject.NULL)
                    .put("security", if (!v2?.realityPubKey.isNullOrBlank()) "reality" else v2?.security ?: JSONObject.NULL)
                    .put("byeDpiEffectivePreset", effectiveByeDpi ?: JSONObject.NULL)
                    .put("available", available)
                    .put("latencyMs", latencyMs)
                    .put("speedBps", speedBps)
                    .put("category", category),
            )
        }

        return JSONObject()
            .put("action", "protocol_matrix_benchmark")
            .put("testedCount", rows.length())
            .put("results", rows)
    }

    private fun executeHttpProbe(
        urlStr: String,
        proxy: Proxy,
        timeoutMs: Int,
        maxReadBytes: Int,
        captureBodyPreview: Int,
    ): JSONObject {
        val out = JSONObject()
            .put("action", "url_probe")
            .put("url", urlStr)
        val started = SystemClock.elapsedRealtime()
        var conn: HttpURLConnection? = null
        return try {
            val target = URL(urlStr)
            if (proxy == Proxy.NO_PROXY) {
                runCatching { InetAddress.getAllByName(target.host) }.getOrNull()?.let { ips ->
                    out.put("resolvedIps", JSONArray(ips.mapNotNull { it.hostAddress }))
                }
            }
            val opened = (target.openConnection(proxy) as HttpURLConnection).apply {
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                instanceFollowRedirects = false
                setRequestProperty("Accept-Encoding", "identity")
                setRequestProperty("User-Agent", "TunXBox-Sandbox/1.0")
            }
            conn = opened
            val code = opened.responseCode
            val headerLatencyMs = (SystemClock.elapsedRealtime() - started).coerceAtLeast(1L)

            if (opened is HttpsURLConnection) {
                runCatching {
                    out.put("cipherSuite", opened.cipherSuite)
                }
            }
            val selectedHeaders = JSONObject()
            for (h in listOf("content-type", "content-length", "server", "location", "cf-ray")) {
                opened.getHeaderField(h)?.let { selectedHeaders.put(h, it) }
            }

            var totalRead = 0L
            val previewBytes = ByteArray(captureBodyPreview)
            var previewLen = 0
            if (maxReadBytes > 0) {
                val stream = runCatching {
                    if (code in 200..399) opened.inputStream else opened.errorStream
                }.getOrNull()
                if (stream != null) {
                    val buf = ByteArray(8192)
                    stream.use { input ->
                        while (totalRead < maxReadBytes) {
                            val remain = (maxReadBytes - totalRead).toInt().coerceAtMost(buf.size)
                            val n = input.read(buf, 0, remain)
                            if (n < 0) break
                            if (previewLen < captureBodyPreview) {
                                val take = (captureBodyPreview - previewLen).coerceAtMost(n)
                                System.arraycopy(buf, 0, previewBytes, previewLen, take)
                                previewLen += take
                            }
                            totalRead += n
                        }
                    }
                }
            }

            val totalMs = (SystemClock.elapsedRealtime() - started).coerceAtLeast(1L)
            val speedBps = if (totalRead >= 4096) (totalRead * 1000L) / totalMs else 0L

            out.put("ok", code in 200..399)
                .put("statusCode", code)
                .put("latencyMs", headerLatencyMs)
                .put("totalMs", totalMs)
                .put("bytesRead", totalRead)
                .put("speedBps", speedBps)
                .put("headers", selectedHeaders)
            if (previewLen > 0) {
                out.put("bodyPreview", DiagnosticLogRedactor.redact(String(previewBytes, 0, previewLen, Charsets.UTF_8)))
            }
            out
        } catch (t: Throwable) {
            out.put("ok", false)
                .put("latencyMs", (SystemClock.elapsedRealtime() - started).coerceAtLeast(1L))
                .put("category", SubscriptionFailureCategory.fromThrowable(t).code)
                .put("error", DiagnosticLogRedactor.redactLine("${t.javaClass.simpleName}: ${t.message.orEmpty()}"))
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    private fun handleSocksDirectResolveRelay(context: Context, client: Socket, targetSocksPort: Int) {
        var upstream: Socket? = null
        try {
            client.soTimeout = 10_000
            val cIn = client.getInputStream()
            val cOut = client.getOutputStream()

            val ver = cIn.read()
            val nMethods = cIn.read()
            if (ver != 0x05 || nMethods <= 0) return
            val methods = ByteArray(nMethods)
            var mRead = 0
            while (mRead < nMethods) {
                val n = cIn.read(methods, mRead, nMethods - mRead)
                if (n < 0) return
                mRead += n
            }

            val up = Socket()
            up.connect(InetSocketAddress("127.0.0.1", targetSocksPort), 5_000)
            up.soTimeout = 10_000
            upstream = up
            val uIn = up.getInputStream()
            val uOut = up.getOutputStream()

            // Forward greeting (no-auth).
            uOut.write(byteArrayOf(0x05, 0x01, 0x00))
            uOut.flush()
            val uChoice = ByteArray(2)
            if (uIn.read(uChoice) != 2) return
            cOut.write(byteArrayOf(0x05, uChoice[1]))
            cOut.flush()

            // Read SOCKS5 request header: VER, CMD, RSV, ATYP.
            val reqHead = ByteArray(4)
            var hRead = 0
            while (hRead < 4) {
                val n = cIn.read(reqHead, hRead, 4 - hRead)
                if (n < 0) return
                hRead += n
            }
            val atyp = reqHead[3].toInt() and 0xFF
            val outReq = mutableListOf(reqHead[0], reqHead[1], reqHead[2])
            if (atyp == 0x03) {
                val dLen = cIn.read()
                if (dLen <= 0) return
                val domainBytes = ByteArray(dLen)
                var dRead = 0
                while (dRead < dLen) {
                    val n = cIn.read(domainBytes, dRead, dLen - dRead)
                    if (n < 0) return
                    dRead += n
                }
                val portBytes = ByteArray(2)
                if (cIn.read(portBytes) != 2) return
                val host = String(domainBytes, Charsets.UTF_8)
                val resolved = resolvePhysicalIpv4(context, host)
                if (resolved != null) {
                    outReq.add(0x01)
                    resolved.address.forEach { outReq.add(it) }
                } else {
                    outReq.add(0x03)
                    outReq.add(dLen.toByte())
                    domainBytes.forEach { outReq.add(it) }
                }
                outReq.add(portBytes[0])
                outReq.add(portBytes[1])
                uOut.write(outReq.toByteArray())
            } else {
                val addrBytes = when (atyp) {
                    0x01 -> ByteArray(6)
                    0x04 -> ByteArray(18)
                    else -> return
                }
                var aRead = 0
                while (aRead < addrBytes.size) {
                    val n = cIn.read(addrBytes, aRead, addrBytes.size - aRead)
                    if (n < 0) return
                    aRead += n
                }
                uOut.write(reqHead)
                uOut.write(addrBytes)
            }
            uOut.flush()

            client.soTimeout = 0
            up.soTimeout = 0
            val c2u = Thread {
                runCatching {
                    cIn.copyTo(uOut)
                    uOut.flush()
                }
                runCatching { up.shutdownOutput() }
            }.apply {
                isDaemon = true
                start()
            }
            runCatching {
                uIn.copyTo(cOut)
                cOut.flush()
            }
            runCatching { client.shutdownOutput() }
            runCatching { c2u.join(300) }
        } catch (_: Throwable) {
        } finally {
            runCatching { upstream?.close() }
            runCatching { client.close() }
        }
    }

    private fun ipLeakCheck(context: Context, args: JSONObject, probeLock: Any): JSONObject {
        val rawUrl = args.optString("url", "").trim().ifBlank { "https://api.ipify.org" }
        val urlStr = DiagnosticSandboxPolicy.sanitizeProbeUrl(rawUrl)
        val timeoutMs = args.optInt("timeout_ms", 6_000).coerceIn(1_000, 15_000)

        fun fetchIpOverNetwork(network: android.net.Network?, proxy: Proxy?): JSONObject {
            val out = JSONObject().put("url", urlStr)
            val started = SystemClock.elapsedRealtime()
            var conn: HttpURLConnection? = null
            return try {
                val parsed = URL(urlStr)
                conn = (if (network != null) network.openConnection(parsed) else parsed.openConnection(proxy ?: Proxy.NO_PROXY)) as HttpURLConnection
                conn.connectTimeout = timeoutMs
                conn.readTimeout = timeoutMs
                conn.instanceFollowRedirects = true
                conn.setRequestProperty("User-Agent", "TunXBox-Sandbox/1.0")
                val code = conn.responseCode
                val stream = if (code in 200..399) conn.inputStream else (conn.errorStream ?: conn.inputStream)
                val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }?.trim().orEmpty().take(128)
                out.put("ok", code in 200..399)
                    .put("statusCode", code)
                    .put("ip", body)
                    .put("latencyMs", (SystemClock.elapsedRealtime() - started).coerceAtLeast(1L))
            } catch (t: Throwable) {
                out.put("ok", false)
                    .put("latencyMs", (SystemClock.elapsedRealtime() - started).coerceAtLeast(1L))
                    .put("error", DiagnosticLogRedactor.redactLine("${t.javaClass.simpleName}: ${t.message.orEmpty()}"))
            } finally {
                runCatching { conn?.disconnect() }
            }
        }

        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val physicalNet = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && cm != null) {
            cm.allNetworks.firstOrNull { net ->
                val caps = cm.getNetworkCapabilities(net) ?: return@firstOrNull false
                !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                    caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            }
        } else {
            null
        }
        val directProbe = fetchIpOverNetwork(physicalNet, Proxy.NO_PROXY)

        val vpnConnected = DataStore.serviceState.connected
        val tunnelProbe = if (vpnConnected) {
            val hasMixed = DataStore.serviceMode != Key.MODE_VPN ||
                !DataStore.ruProtection ||
                DataStore.allowAccess ||
                DataStore.appendHttpProxy
            val p = if (hasMixed) {
                Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", DataStore.mixedPort))
            } else {
                Proxy.NO_PROXY
            }
            fetchIpOverNetwork(null, p)
        } else {
            JSONObject().put("ok", false).put("error", "VPN tunnel is not connected")
        }

        val exitId = DataStore.globalExitProxy
        val exitEntity = if (DataStore.globalExitProxyEnabled && exitId > 0L) {
            runCatching { ProfileManager.getProfile(exitId) }.getOrNull()
        } else {
            null
        }
        val expectedExitIp = exitEntity?.let { ent ->
            runCatching {
                val host = ent.requireBean().serverAddress
                if (host.isBlank()) null else resolvePhysicalIpv4(context, host)?.hostAddress ?: host
            }.getOrNull()
        }

        val directIp = directProbe.optString("ip", "")
        val tunnelIp = tunnelProbe.optString("ip", "")
        val includeRuProbe = args.optBoolean("include_ru_probe", false)
        val forceRuProbe = args.optBoolean("force_ru_probe", false)
        val ruDirectProbe = when {
            !vpnConnected -> JSONObject().put("ok", false).put("skipped", true).put("reason", "vpn_disconnected")
            !includeRuProbe && !forceRuProbe -> JSONObject().put("ok", false).put("skipped", true).put("reason", "opt_in_only")
            !DataStore.ruProtection && !forceRuProbe -> JSONObject().put("ok", false).put("skipped", true).put("reason", "ruProtection_disabled")
            else -> runBlocking(Dispatchers.IO) {
                executeHttpProbe("https://ya.ru", Proxy.NO_PROXY, timeoutMs, 1024, 0)
            }
        }

        return JSONObject()
            .put("action", "ip_leak_check")
            .put("vpnConnected", vpnConnected)
            .put("ruProtection", DataStore.ruProtection)
            .put("globalExitProxyEnabled", DataStore.globalExitProxyEnabled)
            .put("globalExitProxyId", exitId)
            .put("expectedExitIp", expectedExitIp ?: JSONObject.NULL)
            .put("directProbe", directProbe)
            .put("tunnelProbe", tunnelProbe)
            .put("ruDirectProbe", ruDirectProbe)
            .put("ipsDiffer", directIp.isNotBlank() && tunnelIp.isNotBlank() && directIp != tunnelIp)
            .put(
                "expectedVpsMatchesTunnel",
                expectedExitIp != null && tunnelIp.isNotBlank() && tunnelIp == expectedExitIp,
            )
    }

    private fun resolvePhysicalIpv4(context: Context, host: String): Inet4Address? {
        fun isFakeIp(addr: Inet4Address): Boolean {
            val b = addr.address
            val b0 = b[0].toInt() and 0xFF
            val b1 = b[1].toInt() and 0xFF
            return b0 == 198 && (b1 == 18 || b1 == 19)
        }
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        if (cm != null) {
            val physicalNets = cm.allNetworks.filter { net ->
                val caps = cm.getNetworkCapabilities(net) ?: return@filter false
                !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                    caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            }
            for (net in physicalNets) {
                val resolved = runCatching { net.getAllByName(host) }.getOrNull().orEmpty()
                    .filterIsInstance<Inet4Address>()
                    .firstOrNull { !isFakeIp(it) && !it.isLoopbackAddress }
                if (resolved != null) return resolved
            }
        }
        return runCatching { InetAddress.getAllByName(host) }.getOrNull().orEmpty()
            .filterIsInstance<Inet4Address>()
            .firstOrNull { !isFakeIp(it) && !it.isLoopbackAddress }
    }

    private fun reserveLoopbackPort(): Int =
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }

    private class IsolatedHttpProbeInstance(
        profile: ProxyEntity,
        private val socksPort: Int,
        private val byeDpiOverridePresetId: String? = null,
    ) : BoxInstance(profile) {
        init {
            processes = GuardedProcessPool { Logs.w(it) }
        }

        override fun buildConfig() {
            val base = buildConfig(profile, true, byeDpiOverridePresetId = byeDpiOverridePresetId)
            val root = JSONObject(base.config)
            val inbounds = root.optJSONArray("inbounds") ?: JSONArray()
            val socks = JSONObject()
                .put("type", "socks")
                .put("tag", "sandbox-in")
                .put("listen", "127.0.0.1")
                .put("listen_port", socksPort)
            val updated = JSONArray().put(socks)
            for (i in 0 until inbounds.length()) {
                updated.put(inbounds.get(i))
            }
            root.put("inbounds", updated)
            base.config = root.toString()
            config = base
        }

        override suspend fun loadConfig() {
            Libcore.setLogEnabled(DataStore.logLevel > 0)
            box = Libcore.newSingBoxInstance(config.config, LocalResolverImpl)
        }
    }
}
