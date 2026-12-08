package io.nekohasekai.sagernet.ui.tv

import io.nekohasekai.sagernet.group.SubscriptionFailureCategory

enum class TvOverlayMode(val id: String) {
    OFF("off"),
    ALERTS_ONLY("alerts"),
    ALL("all");

    companion object {
        fun fromId(raw: String?): TvOverlayMode = when (raw?.trim()?.lowercase()) {
            "alerts", "alerts_only" -> ALERTS_ONLY
            "all" -> ALL
            else -> OFF
        }
    }
}

enum class TvOverlaySeverity {
    INFO,
    SUCCESS,
    WARNING,
    ERROR,
}

enum class TvOverlayEventKind(
    val alertLevelOnly: Boolean,
    val cooldownMs: Long,
    val defaultDurationMs: Long,
) {
    PROBE_FIRST_FAIL(alertLevelOnly = true, cooldownMs = 45_000L, defaultDurationMs = 4_500L),
    HIGH_LATENCY(alertLevelOnly = false, cooldownMs = 60_000L, defaultDurationMs = 4_500L),
    SPEED_DEGRADED(alertLevelOnly = false, cooldownMs = 60_000L, defaultDurationMs = 4_500L),
    FAILOVER_SWITCHING(alertLevelOnly = true, cooldownMs = 2_500L, defaultDurationMs = 5_000L),
    FAILOVER_EXHAUSTED(alertLevelOnly = true, cooldownMs = 20_000L, defaultDurationMs = 6_500L),
    RECOVERED(alertLevelOnly = true, cooldownMs = 5_000L, defaultDurationMs = 4_000L),
    BYEDPI_ACTIVE(alertLevelOnly = false, cooldownMs = 15_000L, defaultDurationMs = 4_000L),
    NETWORK_LOST(alertLevelOnly = true, cooldownMs = 15_000L, defaultDurationMs = 5_500L),
    NETWORK_CHANGED(alertLevelOnly = false, cooldownMs = 10_000L, defaultDurationMs = 3_500L),
    CORE_ERROR(alertLevelOnly = true, cooldownMs = 3_000L, defaultDurationMs = 6_000L),
    MANUAL_CONNECTED(alertLevelOnly = false, cooldownMs = 5_000L, defaultDurationMs = 3_500L),
    TEST(alertLevelOnly = true, cooldownMs = 0L, defaultDurationMs = 4_500L),
}

data class TvOverlayMessage(
    val kind: TvOverlayEventKind,
    val severity: TvOverlaySeverity,
    val title: String,
    val detail: String,
    val durationMs: Long = 0L,
)

object TvOverlayDurationPolicy {
    const val DEFAULT_SECONDS = 5
    const val MIN_SECONDS = 2
    const val MAX_SECONDS = 15
    val SUPPORTED_SECONDS = listOf(2, 3, 5, 7, 10, 15)

    fun normalizeSeconds(raw: Int): Int = raw.coerceIn(MIN_SECONDS, MAX_SECONDS)
}

/**
 * Pure JVM policy gating overlay notifications by user mode, per-kind cooldown, and duplicate suppression.
 */
class TvOverlayCooldownGate(
    private val duplicateWindowMs: Long = 4_000L,
) {
    private val lastByKind = HashMap<TvOverlayEventKind, Long>()
    private var lastSignature: String = ""
    private var lastSignatureAtMs: Long = 0L

    fun reset() {
        lastByKind.clear()
        lastSignature = ""
        lastSignatureAtMs = 0L
    }

    fun shouldShow(
        mode: TvOverlayMode,
        message: TvOverlayMessage,
        nowMs: Long,
    ): Boolean {
        if (message.kind == TvOverlayEventKind.TEST) return true
        if (mode == TvOverlayMode.OFF) return false
        if (mode == TvOverlayMode.ALERTS_ONLY && !message.kind.alertLevelOnly) return false

        val sig = "${message.kind}:${message.title}|${message.detail}"
        if (sig == lastSignature && nowMs >= lastSignatureAtMs && (nowMs - lastSignatureAtMs) < duplicateWindowMs) {
            return false
        }

        val cooldown = message.kind.cooldownMs
        val prevAt = lastByKind[message.kind]
        if (cooldown > 0L && prevAt != null && nowMs >= prevAt && (nowMs - prevAt) < cooldown) {
            return false
        }

        lastByKind[message.kind] = nowMs
        lastSignature = sig
        lastSignatureAtMs = nowMs
        return true
    }
}

/**
 * Detects real-world YouTube stuttering patterns before complete tunnel loss:
 * 1) Consecutive high-latency URL probes (`>= 1200ms`)
 * 2) Upstream requests flowing while downstream stalls (`tx >= 512 B/s` and `rx == 0` for `>= 6s`).
 */
class TvYoutubeStallDetector(
    private val highLatencyThresholdMs: Int = DEFAULT_HIGH_LATENCY_MS,
    private val stallDurationMs: Long = DEFAULT_STALL_DURATION_MS,
) {
    companion object {
        const val DEFAULT_HIGH_LATENCY_MS = 1_200
        const val DEFAULT_STALL_DURATION_MS = 6_000L
        const val MIN_TX_BYTES_PER_SEC = 512L
    }

    private var consecutiveHighLatency = 0
    private var txWithoutRxSinceMs = 0L

    fun reset() {
        consecutiveHighLatency = 0
        txWithoutRxSinceMs = 0L
    }

    /** Returns true when two consecutive probes succeeded slowly (`>= highLatencyThresholdMs`). */
    fun onUrlProbe(available: Boolean, latencyMs: Int): Boolean {
        if (!available || latencyMs <= 0) {
            consecutiveHighLatency = 0
            return false
        }
        if (latencyMs >= highLatencyThresholdMs) {
            consecutiveHighLatency++
            return consecutiveHighLatency >= 2
        }
        consecutiveHighLatency = 0
        return false
    }

    /** Returns true once outbound traffic runs without any inbound response for [stallDurationMs]. */
    fun onTrafficSample(txRateBps: Long, rxRateBps: Long, nowMs: Long): Boolean {
        if (rxRateBps > 0L || txRateBps < MIN_TX_BYTES_PER_SEC) {
            txWithoutRxSinceMs = 0L
            return false
        }
        if (txWithoutRxSinceMs == 0L) {
            txWithoutRxSinceMs = nowMs
            return false
        }
        if (nowMs - txWithoutRxSinceMs >= stallDurationMs) {
            txWithoutRxSinceMs = nowMs
            return true
        }
        return false
    }
}

object TvOverlayFailureText {
    fun describeCategoryRu(category: SubscriptionFailureCategory?): String =
        describeCategory(category, context = null)

    fun describeCategory(
        category: SubscriptionFailureCategory?,
        context: android.content.Context? = null,
    ): String {
        return when (category) {
            SubscriptionFailureCategory.TLS_TIME -> io.nekohasekai.sagernet.utils.AppLanguage.string(
                context,
                io.nekohasekai.sagernet.R.string.tv_fail_cat_tls_time,
            ) { "неверное время устройства или истёк сертификат" }
            SubscriptionFailureCategory.TLS_TRUST -> io.nekohasekai.sagernet.utils.AppLanguage.string(
                context,
                io.nekohasekai.sagernet.R.string.tv_fail_cat_tls_trust,
            ) { "ошибка проверки сертификата TLS" }
            SubscriptionFailureCategory.REALITY -> io.nekohasekai.sagernet.utils.AppLanguage.string(
                context,
                io.nekohasekai.sagernet.R.string.tv_fail_cat_reality,
            ) { "ошибка проверки REALITY (SNI / PublicKey)" }
            SubscriptionFailureCategory.UNSUPPORTED -> io.nekohasekai.sagernet.utils.AppLanguage.string(
                context,
                io.nekohasekai.sagernet.R.string.tv_fail_cat_unsupported,
            ) { "неподдерживаемый транспорт или параметры профиля" }
            SubscriptionFailureCategory.DNS -> io.nekohasekai.sagernet.utils.AppLanguage.string(
                context,
                io.nekohasekai.sagernet.R.string.tv_fail_cat_dns,
            ) { "ошибка DNS (имя сервера не найдено)" }
            SubscriptionFailureCategory.TIMEOUT -> io.nekohasekai.sagernet.utils.AppLanguage.string(
                context,
                io.nekohasekai.sagernet.R.string.tv_fail_cat_timeout,
            ) { "сервер не отвечает (таймаут)" }
            SubscriptionFailureCategory.HTTP -> io.nekohasekai.sagernet.utils.AppLanguage.string(
                context,
                io.nekohasekai.sagernet.R.string.tv_fail_cat_http,
            ) { "HTTP-ошибка узла или проверки" }
            SubscriptionFailureCategory.EMPTY -> io.nekohasekai.sagernet.utils.AppLanguage.string(
                context,
                io.nekohasekai.sagernet.R.string.tv_fail_cat_empty,
            ) { "нет данных или пустой ответ" }
            SubscriptionFailureCategory.LOCAL_SAVE -> io.nekohasekai.sagernet.utils.AppLanguage.string(
                context,
                io.nekohasekai.sagernet.R.string.tv_fail_cat_local_save,
            ) { "ошибка локального сохранения" }
            SubscriptionFailureCategory.CHANGED -> io.nekohasekai.sagernet.utils.AppLanguage.string(
                context,
                io.nekohasekai.sagernet.R.string.tv_fail_cat_changed,
            ) { "профиль изменён" }
            SubscriptionFailureCategory.CLOSED -> io.nekohasekai.sagernet.utils.AppLanguage.string(
                context,
                io.nekohasekai.sagernet.R.string.tv_fail_cat_closed,
            ) { "соединение оборвано (EOF / сброс узла)" }
            SubscriptionFailureCategory.REFUSED -> io.nekohasekai.sagernet.utils.AppLanguage.string(
                context,
                io.nekohasekai.sagernet.R.string.tv_fail_cat_refused,
            ) { "сервер отклонил подключение" }
            SubscriptionFailureCategory.NETWORK -> io.nekohasekai.sagernet.utils.AppLanguage.string(
                context,
                io.nekohasekai.sagernet.R.string.tv_fail_cat_network,
            ) { "нет физической сети или маршрута" }
            SubscriptionFailureCategory.TLS_HANDSHAKE -> io.nekohasekai.sagernet.utils.AppLanguage.string(
                context,
                io.nekohasekai.sagernet.R.string.tv_fail_cat_tls_handshake,
            ) { "сбой TLS-рукопожатия или сброс канала" }
            SubscriptionFailureCategory.CORE -> io.nekohasekai.sagernet.utils.AppLanguage.string(
                context,
                io.nekohasekai.sagernet.R.string.tv_fail_cat_core,
            ) { "сбой ядра или ByeDPI" }
            SubscriptionFailureCategory.BUSY -> io.nekohasekai.sagernet.utils.AppLanguage.string(
                context,
                io.nekohasekai.sagernet.R.string.tv_fail_cat_busy,
            ) { "проверка занята" }
            SubscriptionFailureCategory.INVALID -> io.nekohasekai.sagernet.utils.AppLanguage.string(
                context,
                io.nekohasekai.sagernet.R.string.tv_fail_cat_invalid,
            ) { "некорректные параметры профиля" }
            SubscriptionFailureCategory.UNKNOWN, null -> io.nekohasekai.sagernet.utils.AppLanguage.string(
                context,
                io.nekohasekai.sagernet.R.string.tv_fail_cat_unknown,
            ) { "сбой соединения" }
        }
    }
}
