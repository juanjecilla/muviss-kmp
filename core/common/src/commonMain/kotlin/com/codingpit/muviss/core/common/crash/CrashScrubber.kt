package com.codingpit.muviss.core.common.crash

/**
 * Strips credentials out of text on its way to Sentry.
 *
 * The TMDB key travels as `?api_key=` on every request and the Supabase anon key
 * as an `apikey` header, and HTTP client errors put the request URL in their
 * message — so without this, a failed search would send the key baked into the
 * app to a third party inside the crash report. `docs/PRIVACY.md` promises the
 * reverse. It pairs with EPIC 27 (network hardening), which stops such messages
 * being built in the first place; this is the net under it.
 *
 * Deliberately over-eager: `token: expired` becomes `token: [redacted]`. A report
 * that loses a word is fine; one that leaks a key is not.
 */
object CrashScrubber {
    const val REDACTED: String = "[redacted]"

    // `name = value` / `name: value` / `"name":"value"` / `?name=value`. Group 1 is
    // the key, group 2 the separator (with any quotes), group 3 the secret.
    private val keyed = Regex(
        """(api[_-]?key|access[_-]?token|refresh[_-]?token|id[_-]?token|client[_-]?secret|code[_-]?verifier|secret|password|passwd|token)(["']?\s*[=:]\s*["']?)([^&\s"',;#)]+)""",
        RegexOption.IGNORE_CASE,
    )

    private val bearer = Regex("""\bBearer\s+[A-Za-z0-9._~+/=-]+""", RegexOption.IGNORE_CASE)

    // A credential with no name in front of it, by shape alone (EPIC 46): an Own TMDB Key is typed by a
    // person, so it can turn up in text that never says `api_key` — a validation message, a copied
    // log line. A v4 read token is a JWT; a v3 key is 32 hex characters. The hex run also matches a
    // dashless UUID or an MD5, and losing those is the price of being sure about the key.
    private val jwt = Regex("""\beyJ[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+""")
    private val hex32 = Regex("""\b[0-9a-fA-F]{32}\b""")

    // Where an app is installed, a directory the OS names differently on every device.
    private val appleInstall = Regex("""(/containers/(?:Bundle|Data)/Application/)[^/]+""", RegexOption.IGNORE_CASE)
    private val androidInstall = Regex("""(/app/)(?:~~[^/]+/)?([A-Za-z0-9_.]+)-[^/]+""")

    /** A code file's path without the part that is particular to one installation of the app. */
    fun scrubInstallPath(path: String?): String? = path?.let { androidInstall.replace(appleInstall.replace(it, "$1-"), "$1$2") }

    fun scrub(text: String): String {
        val named = bearer
            .replace(keyed.replace(text) { m -> m.groupValues[1] + m.groupValues[2] + REDACTED }) { "Bearer $REDACTED" }
        return hex32.replace(jwt.replace(named, REDACTED), REDACTED)
    }

    /** For the SDK's nullable fields. */
    fun scrubOrNull(text: String?): String? = text?.let(::scrub)

    /**
     * [scrub] for a field that holds any value: text at any depth of maps and lists is scrubbed, the rest is kept as is.
     *
     * A map or list with nothing to scrub is returned itself, not a copy: on Apple platforms a copy turns the
     * dictionary's booleans into numbers.
     */
    fun scrubValue(value: Any?): Any? = when (value) {
        is String -> scrub(value)
        is Map<*, *> -> value.mapValues { (_, nested) -> scrubValue(nested) }.takeIf { it != value } ?: value
        is List<*> -> value.map(::scrubValue).takeIf { it != value } ?: value
        else -> value
    }

    /**
     * [scrubValue] over an event's contexts, except [TRACE_CONTEXT]: the SDK fills that one itself, and its
     * `trace_id` is 32 hex characters, which [scrub] would take for a key.
     */
    fun scrubContexts(contexts: Map<String, Any>): Map<String, Any> = contexts.mapValues { (name, value) -> if (name == TRACE_CONTEXT) value else scrubValue(value) ?: value }

    private const val TRACE_CONTEXT = "trace"
}
