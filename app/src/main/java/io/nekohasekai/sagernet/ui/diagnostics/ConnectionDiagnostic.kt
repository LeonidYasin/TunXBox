package io.nekohasekai.sagernet.ui.diagnostics

import android.content.Context
import android.os.Build
import io.nekohasekai.sagernet.BuildConfig
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.fmt.v2ray.StandardV2RayBean
import io.nekohasekai.sagernet.fmt.hysteria.HysteriaBean
import io.nekohasekai.sagernet.group.ConnectionTestResult
import io.nekohasekai.sagernet.group.SubscriptionFailureCategory
import io.nekohasekai.sagernet.group.SubscriptionFailurePresentation
import libcore.Libcore
import org.json.JSONObject

enum class DiagnosticStage { STARTUP, DEPENDENCY, RUNTIME, URL_TEST }
/** Strict whitelist. Raw error messages, names, hosts, URLs and credentials are never retained. */
data class ConnectionDiagnostic(val profile: Long,val at: Long,val stage: DiagnosticStage,
    val category: SubscriptionFailureCategory?,val protocol: String="unknown",val transport: String="unknown",
    val security: String="unknown",val elapsed: Int=-1) {
    fun encode()=JSONObject().put("v",1).put("profile",profile).put("at",at).put("stage",stage.name)
        .put("category",category?.name?:"-").put("protocol",protocol).put("transport",transport)
        .put("security",security).put("elapsed",elapsed).toString()
    companion object {
        private val protocols=setOf("SOCKS","SOCKS4","SOCKS4A","SOCKS5","HTTP","HTTPS","Shadowsocks","VMess","VLESS","Trojan","Trojan-Go","Mieru","Naïve","Hysteria1","Hysteria2","SSH","WireGuard","TUIC","ShadowTLS","AnyTLS","unknown")
        private val transports=setOf("tcp","raw","http","ws","quic","grpc","httpupgrade","xhttp","splithttp","kcp","mkcp","domainsocket","unknown")
        private val securities=setOf("tls","reality","none","unknown")
        fun decode(value: String?): ConnectionDiagnostic?=runCatching {
            require(value!=null&&value.length<=1024)
            val j=JSONObject(value);require(j.getInt("v")==1)
            val r=ConnectionDiagnostic(j.getLong("profile"),j.getLong("at"),DiagnosticStage.valueOf(j.getString("stage")),
                j.getString("category").let {if(it=="-")null else SubscriptionFailureCategory.valueOf(it)},
                j.getString("protocol"),j.getString("transport"),j.getString("security"),j.getInt("elapsed"))
            require(r.profile>=0&&r.at>0&&r.protocol in protocols&&r.transport in transports&&r.security in securities)
            require(if(r.category==null)r.stage==DiagnosticStage.URL_TEST&&r.elapsed>=0 else r.elapsed==-1)
            r
        }.getOrNull()
        fun capture(entity: ProxyEntity?,profile: Long,stage: DiagnosticStage,category: SubscriptionFailureCategory?,at: Long=System.currentTimeMillis(),elapsed: Int=-1): ConnectionDiagnostic {
            val source=entity?.takeIf {it.id==profile}
            val sourceBean=runCatching {source?.requireBean()}.getOrNull()
            val bean=sourceBean as? StandardV2RayBean
            val hysteria=sourceBean as? HysteriaBean
            val protocol=runCatching {source?.displayType()}.getOrNull()?.takeIf {it in protocols}?:"unknown"
            return ConnectionDiagnostic(profile,at,stage,category,protocol,
                (if(hysteria!=null&&hysteria.protocol==HysteriaBean.PROTOCOL_UDP)"quic" else bean?.type?.lowercase(java.util.Locale.ROOT))?.takeIf {it in transports}?:"unknown",
                (if(hysteria!=null)"tls" else if(!bean?.realityPubKey.isNullOrBlank())"reality" else bean?.security?.lowercase(java.util.Locale.ROOT))?.takeIf {it in securities}?:"unknown",elapsed)
        }
    }
}
/** Room-backed key-value store: the VPN service runs in :bg, not the UI process. Last completed attempt only. */
object ConnectionDiagnosticJournal {
    private const val KEY="tunxbox_connection_diagnostic_v1"
    fun clear() {runCatching {DataStore.configurationStore.remove(KEY)}}
    fun read(profile: Long)=runCatching {ConnectionDiagnostic.decode(DataStore.configurationStore.getString(KEY))?.takeIf {it.profile==profile}}.getOrNull()
    fun write(value: ConnectionDiagnostic) {
        if(ConnectionDiagnostic.decode(value.encode())==null)return
        runCatching {
            // SQLite transaction serializes the :bg native result and UI timeout writes.
            io.nekohasekai.sagernet.database.preference.PublicDatabase.instance.runInTransaction {
                val previous=ConnectionDiagnostic.decode(DataStore.configurationStore.getString(KEY))
                if(previous==null||previous.profile!=value.profile||previous.at<=value.at)
                    DataStore.configurationStore.putString(KEY,value.encode())
            }
        }
    }
    fun startup(entity: ProxyEntity,category: SubscriptionFailureCategory,stage: DiagnosticStage=DiagnosticStage.STARTUP) = write(ConnectionDiagnostic.capture(entity,entity.id,stage,category))
    fun url(entity: ProxyEntity?,result: ConnectionTestResult)=write(ConnectionDiagnostic.capture(entity,result.profileId,DiagnosticStage.URL_TEST,result.category,result.attemptedAt,result.elapsedMs))
}
object ConnectionDiagnosticReport {
    fun reason(context: Context,category: SubscriptionFailureCategory)=when(category) {
        SubscriptionFailureCategory.TIMEOUT->context.getString(R.string.diagnostic_timeout_explanation)
        SubscriptionFailureCategory.TLS_TRUST->context.getString(R.string.diagnostic_tls_explanation)
        SubscriptionFailureCategory.TLS_TIME->context.getString(R.string.diagnostic_tls_time_explanation)
        SubscriptionFailureCategory.DNS->context.getString(R.string.diagnostic_dns_explanation)
        SubscriptionFailureCategory.CHANGED->context.getString(R.string.diagnostic_changed_explanation)
        SubscriptionFailureCategory.HTTP, SubscriptionFailureCategory.EMPTY, SubscriptionFailureCategory.LOCAL_SAVE, SubscriptionFailureCategory.UNKNOWN->context.getString(R.string.diagnostic_unknown_explanation)
        else->SubscriptionFailurePresentation.reason(context,category)
    }

    fun offlineText(record: ConnectionDiagnostic?, extended: ExtendedConnectionDiagnostics.Report?=null): String = buildString {
        appendLine("TunXBox short diagnostic (not full report)")
        appendLine("APK ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
        appendLine("Commit ${BuildConfig.BUILD_COMMIT.take(12)}; Android ${Build.VERSION.SDK_INT}")
        val safe=record?.takeIf {ConnectionDiagnostic.decode(it.encode())!=null}
        if(safe==null) appendLine("No completed active-core attempt") else {
            appendLine("Attempt ${safe.at}; ${safe.stage}; NET_${safe.category?.name?:"OK"}")
            appendLine("${safe.protocol}/${safe.transport}/${safe.security}; URL RTT ${safe.elapsed} ms")
        }
        extended?.let {report ->
            appendLine("Extended attempt ${report.at}")
            (report.steps.filter {it.outcome=="FAIL"||it.outcome=="TIMEOUT"}+report.steps.filter {it.outcome!="FAIL"&&it.outcome!="TIMEOUT"}).take(6)
        }?.forEach {step ->
            val stage=DiagnosticVocabulary.stage(step.stage)
            val outcome=DiagnosticVocabulary.outcome(step.outcome).let {if(it.startsWith("SKIPPED_"))"SKIPPED" else it}
            appendLine("$stage $outcome${step.category?.let {" NET_${it.name}"}?:""}${step.evidence?.let {" TLS_${it.name}"}?:""}")
        }
        appendLine("Snapshot only; VPN started != Internet verified. No endpoints/keys/logs.")
    }.also { require(it.toByteArray(Charsets.UTF_8).size<=1400) }

    fun text(context: Context,record: ConnectionDiagnostic?,sent: Long?=null,received: Long?=null,extended: ExtendedConnectionDiagnostics.Report?=null): String = buildString {
        appendLine(DiagnosticPresentation.summary(context,record,extended))
        appendLine("TunXBox connection diagnostic · schema 1")
        appendLine("APK: ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
        appendLine("Commit: ${BuildConfig.BUILD_COMMIT}")
        appendLine("CI: ${BuildConfig.BUILD_RUN_NUMBER} / ${BuildConfig.BUILD_RUN_ID}")
        appendLine("Core source: ${BuildConfig.CORE_SOURCE_COMMIT}")
        appendLine("sing-box: ${runCatching {Libcore.versionBox()}.getOrDefault("unavailable")}")
        appendLine("Statistics interval setting: ${DataStore.speedInterval} ms; session totals independent of notification setting")
        appendLine("Android API: ${Build.VERSION.SDK_INT} · ABI: ${Build.SUPPORTED_ABIS.joinToString()}")
        appendLine()
        if(record==null)appendLine(context.getString(R.string.diagnostic_none)) else {
            appendLine("Attempt: ${java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss XXX",java.util.Locale.ROOT).apply {timeZone=java.util.TimeZone.getTimeZone("UTC")}.format(java.util.Date(record.at))}")
            appendLine("Stage: ${record.stage} · Protocol: ${record.protocol} · Transport: ${record.transport} · Security: ${record.security}")
            appendLine("Code: ${record.category?.let {"NET_${it.name}"}?:"NET_OK"}")
            if(record.elapsed>=0)appendLine("URL RTT: ${record.elapsed} ms")
            record.category?.let {category->appendLine(reason(context,category))}
            if(record.stage==DiagnosticStage.STARTUP&&record.category==SubscriptionFailureCategory.UNSUPPORTED)
                appendLine(context.getString(R.string.diagnostic_unsupported_action))
        }
        if(sent!=null&&received!=null)appendLine("Current session bytes: sent=$sent received=$received")
        else appendLine(context.getString(R.string.diagnostic_counters_missing))
        val timelineEvents = runCatching { DiagnosticTimeline.read().takeLast(10) }.getOrDefault(emptyList())
        if (timelineEvents.isNotEmpty()) {
            appendLine()
            appendLine("Recent diagnostic events (redacted):")
            val iso = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.ROOT).apply {
                timeZone = java.util.TimeZone.getTimeZone("UTC")
            }
            for (ev in timelineEvents) {
                val safeDetail = DiagnosticLogRedactor.redactLine(ev.detail, 140)
                val suffix = if (safeDetail.isNotBlank()) " $safeDetail" else ""
                appendLine("- ${iso.format(java.util.Date(ev.at))} [${ev.process}/${ev.stage}/${ev.code}]$suffix")
            }
        }
        appendLine();appendLine(context.getString(R.string.diagnostic_scope))
        appendLine(context.getString(R.string.diagnostic_privacy))
    }
}
