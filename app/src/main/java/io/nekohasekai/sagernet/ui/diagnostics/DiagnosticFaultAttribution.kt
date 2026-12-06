package io.nekohasekai.sagernet.ui.diagnostics

import android.content.Context
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.group.SubscriptionFailureCategory as C

/** Fault isolation domain separating app/config/core bugs from external server/ISP/DPI issues. */
enum class FaultSide {
    APP_OR_CONFIG,
    EXTERNAL_OR_NETWORK,
    DEVICE_CLOCK_OR_NETWORK,
    NONE,
    INCONCLUSIVE,
}

data class FaultAssessment(
    val side: FaultSide,
    val verifiedSteps: List<String>,
    val failingStep: String?,
)

/**
 * Pure JVM classifier proving which side failed from captured diagnostic evidence.
 */
object DiagnosticFaultAttribution {
    fun assess(
        record: ConnectionDiagnostic?,
        extended: ExtendedConnectionDiagnostics.Report? = null,
    ): FaultAssessment {
        if (extended != null && extended.steps.isNotEmpty()) {
            val verified = extended.steps.filter { it.outcome == "PASS" }.map { DiagnosticVocabulary.stage(it.stage) }
            val firstFail = extended.steps.firstOrNull { it.outcome == "FAIL" || it.outcome == "TIMEOUT" }
            if (firstFail == null) {
                return FaultAssessment(FaultSide.NONE, verified, null)
            }
            val stage = DiagnosticVocabulary.stage(firstFail.stage)
            val cat = firstFail.category
            val side = when {
                stage == "CONFIG_COMPATIBILITY" || cat in setOf(C.UNSUPPORTED, C.INVALID, C.CORE, C.LOCAL_SAVE) ->
                    FaultSide.APP_OR_CONFIG
                stage == "PHYSICAL_BINDING" || cat in setOf(C.NETWORK, C.CHANGED) ->
                    FaultSide.DEVICE_CLOCK_OR_NETWORK
                cat == C.TLS_TIME || firstFail.evidence in setOf(TlsEvidence.EXPIRED, TlsEvidence.NOT_YET_VALID) ->
                    FaultSide.DEVICE_CLOCK_OR_NETWORK
                stage == "ENDPOINT_DNS" && cat == C.DNS ->
                    FaultSide.EXTERNAL_OR_NETWORK
                stage.startsWith("ENDPOINT_TCP") ->
                    FaultSide.EXTERNAL_OR_NETWORK
                stage == "ANDROID_STRICT_TLS" || stage.startsWith("PROFILE_URL") ->
                    FaultSide.EXTERNAL_OR_NETWORK
                cat in setOf(C.REFUSED, C.TIMEOUT, C.CLOSED, C.REALITY, C.TLS_TRUST, C.TLS_HANDSHAKE, C.HTTP, C.EMPTY) ->
                    FaultSide.EXTERNAL_OR_NETWORK
                else -> FaultSide.INCONCLUSIVE
            }
            return FaultAssessment(side, verified, stage)
        }

        if (record == null) return FaultAssessment(FaultSide.INCONCLUSIVE, emptyList(), null)
        val cat = record.category ?: return FaultAssessment(FaultSide.NONE, listOf(record.stage.name), null)
        val side = when {
            record.stage == DiagnosticStage.DEPENDENCY || cat in setOf(C.UNSUPPORTED, C.INVALID, C.CORE, C.LOCAL_SAVE) ->
                FaultSide.APP_OR_CONFIG
            cat in setOf(C.NETWORK, C.CHANGED, C.TLS_TIME) ->
                FaultSide.DEVICE_CLOCK_OR_NETWORK
            cat in setOf(C.DNS, C.REFUSED, C.TIMEOUT, C.CLOSED, C.REALITY, C.TLS_TRUST, C.TLS_HANDSHAKE, C.HTTP, C.EMPTY) ->
                FaultSide.EXTERNAL_OR_NETWORK
            else -> FaultSide.INCONCLUSIVE
        }
        val passed = if (side == FaultSide.EXTERNAL_OR_NETWORK && record.stage == DiagnosticStage.URL_TEST) {
            listOf("CONFIG_COMPATIBILITY", "CORE_STARTUP")
        } else {
            emptyList()
        }
        return FaultAssessment(side, passed, record.stage.name)
    }

    fun format(context: Context, record: ConnectionDiagnostic?, extended: ExtendedConnectionDiagnostics.Report? = null): String {
        val result = assess(record, extended)
        val label = when (result.side) {
            FaultSide.NONE -> context.getString(R.string.diagnostic_side_none)
            FaultSide.APP_OR_CONFIG -> context.getString(R.string.diagnostic_side_internal)
            FaultSide.EXTERNAL_OR_NETWORK -> context.getString(R.string.diagnostic_side_external)
            FaultSide.DEVICE_CLOCK_OR_NETWORK -> context.getString(R.string.diagnostic_side_device)
            FaultSide.INCONCLUSIVE -> context.getString(R.string.diagnostic_side_inconclusive)
        }
        val proof = buildString {
            appendLine(label)
            if (result.verifiedSteps.isNotEmpty()) {
                val localized = result.verifiedSteps.joinToString(" → ") { DiagnosticPresentation.stage(context, it) }
                appendLine(context.getString(R.string.diagnostic_side_verified, localized))
            }
            result.failingStep?.let { step ->
                appendLine(context.getString(R.string.diagnostic_side_failed_at, DiagnosticPresentation.stage(context, step)))
            }
        }
        return proof.trimEnd()
    }
}
