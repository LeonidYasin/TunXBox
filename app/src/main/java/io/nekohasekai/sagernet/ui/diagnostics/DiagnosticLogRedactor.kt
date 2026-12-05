package io.nekohasekai.sagernet.ui.diagnostics

/** Redacts credentials, keys, UUIDs, and query tokens from diagnostic logs and configs. */
object DiagnosticLogRedactor {
    private val jsonSecretKeys = setOf(
        "uuid", "password", "private_key", "public_key", "short_id",
        "auth", "auth_str", "token", "secret", "pre_shared_key", "peer_public_key"
    )
    private val jsonKeyValueRegex = Regex(
        "\"(${jsonSecretKeys.joinToString("|")})\"\\s*:\\s*\"([^\"]*)\"",
        RegexOption.IGNORE_CASE
    )
    private val urlUserInfoRegex = Regex("([a-zA-Z][a-zA-Z0-9+.-]*://)([^/@\\s]+)@")
    private val querySecretRegex = Regex("([?&](?:token|key|secret|password|auth|pbk|sid|uuid)=)([^&#\\s]+)", RegexOption.IGNORE_CASE)
    private val uuidRegex = Regex("\\b[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}\\b")

    fun redact(text: String): String {
        if (text.isEmpty()) return text
        var out = text
        out = jsonKeyValueRegex.replace(out) { m -> "\"${m.groupValues[1]}\": \"[REDACTED]\"" }
        out = urlUserInfoRegex.replace(out) { m -> "${m.groupValues[1]}[REDACTED]@" }
        out = querySecretRegex.replace(out) { m -> "${m.groupValues[1]}[REDACTED]" }
        out = uuidRegex.replace(out, "[UUID-REDACTED]")
        return out
    }

    fun redactLine(line: String, maxLength: Int = 512): String {
        val cleaned = redact(line.replace('\r', ' ').replace('\n', ' ').trim())
        return if (cleaned.length <= maxLength) cleaned else cleaned.substring(0, maxLength) + "..."
    }
}
