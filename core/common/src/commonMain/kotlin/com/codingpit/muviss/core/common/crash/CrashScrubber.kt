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

    /** Stands where a map or list contains itself. */
    const val CIRCULAR: String = "[Circular]"

    /** Stands where a structure is nested past [MAX_DEPTH]. */
    const val TRUNCATED: String = "[Truncated]"

    private const val MAX_DEPTH = 50

    /**
     * [scrub] for a field that holds any value: text at any depth of maps and lists is scrubbed, keys included
     * (a key is chosen by the app, but nothing stops one being built from user data), the rest is kept as is.
     *
     * A map or list with nothing to scrub is returned itself, not a copy: on Apple platforms a copy turns the
     * dictionary's booleans into numbers. A platform whose own collections must stay its own passes [containers]
     * to say how a changed one is rebuilt from the original.
     */
    fun scrubValue(value: Any?): Any? = scrubValue(value, KotlinContainers)

    /** [scrubValue] with the containers rebuilt by [containers] (see [ContainerRebuilder]). */
    fun scrubValue(value: Any?, containers: ContainerRebuilder): Any? = scrubNode(value, containers, ArrayList())

    /** How [scrubValue] rebuilds a map or list in which something changed. */
    interface ContainerRebuilder {
        /**
         * [original] with the entries at the positions in [changes] (their order in [original]) replaced by the pair's
         * key and value; the others as they were. Positions, not keys, so a key is never hashed to find its change.
         */
        fun map(original: Map<*, *>, changes: Map<Int, Pair<Any?, Any?>>): Any

        /** [original] with the elements at the indexes in [changes] replaced; the others as they were. */
        fun list(original: List<*>, changes: Map<Int, Any?>): Any
    }

    private object KotlinContainers : ContainerRebuilder {
        override fun map(original: Map<*, *>, changes: Map<Int, Pair<Any?, Any?>>): Any {
            val rebuilt = LinkedHashMap<Any?, Any?>()
            original.entries.forEachIndexed { i, (key, value) ->
                val change = changes[i]
                if (change != null) rebuilt[change.first] = change.second else rebuilt[key] = value
            }
            return rebuilt
        }

        override fun list(original: List<*>, changes: Map<Int, Any?>): Any = original.mapIndexed { i, element -> if (i in changes) changes[i] else element }
    }

    // [ancestors] holds the containers on the way down, compared by identity: `==` on a structure recurses, so it
    // would overflow on the very cycle this guards against.
    private fun scrubNode(value: Any?, containers: ContainerRebuilder, ancestors: MutableList<Any>): Any? = when (value) {
        is String -> scrub(value)
        is Map<*, *> -> scrubContainer(value, ancestors) { scrubMapEntries(value, containers, ancestors) }
        is List<*> -> scrubContainer(value, ancestors) { scrubListElements(value, containers, ancestors) }
        else -> value
    }

    private inline fun scrubContainer(container: Any, ancestors: MutableList<Any>, scrubbed: () -> Any): Any = when {
        ancestors.any { it === container } -> CIRCULAR

        ancestors.size >= MAX_DEPTH -> TRUNCATED

        else -> {
            ancestors.add(container)
            try {
                scrubbed()
            } finally {
                ancestors.removeAt(ancestors.lastIndex)
            }
        }
    }

    // A scrubbed key that another entry already holds gets a `#2`, `#3`… suffix, the later one in order, so no entry is
    // lost. Only String keys are compared: a scrubbed key is a String, and a non-String key cannot equal one.
    private fun scrubMapEntries(map: Map<*, *>, containers: ContainerRebuilder, ancestors: MutableList<Any>): Any {
        val changes = LinkedHashMap<Int, Pair<Any?, Any?>>()
        val keys = UniqueKeys()
        map.entries.forEachIndexed { i, (key, nested) ->
            val newKey = if (key is String) keys.claim(scrub(key)) else key
            val newValue = scrubNode(nested, containers, ancestors)
            if (differs(key, newKey) || differs(nested, newValue)) changes[i] = newKey to newValue
        }
        return if (changes.isEmpty()) map else containers.map(map, changes)
    }

    /**
     * Hands out the scrubbed keys of one map, context set or tag set, in order. A key already taken gets the next
     * free `#n` suffix; the counter is kept per base key, so n colliding keys cost n claims, not n²: a suffix already
     * handed out is never free again (`taken` only grows), so the search never has to go back over it.
     */
    private class UniqueKeys {
        private val taken = HashSet<String>()
        private val nextSuffix = HashMap<String, Int>()

        fun claim(key: String): String {
            if (taken.add(key)) return key
            var n = nextSuffix[key] ?: 2
            while (true) {
                val candidate = "$key #$n"
                n++
                if (taken.add(candidate)) {
                    nextSuffix[key] = n
                    return candidate
                }
            }
        }
    }

    private fun scrubListElements(list: List<*>, containers: ContainerRebuilder, ancestors: MutableList<Any>): Any {
        val changes = LinkedHashMap<Int, Any?>()
        list.forEachIndexed { i, element ->
            val scrubbed = scrubNode(element, containers, ancestors)
            if (differs(element, scrubbed)) changes[i] = scrubbed
        }
        return if (changes.isEmpty()) list else containers.list(list, changes)
    }

    // Text by content, anything else by identity: a changed container is a new object, an unchanged one is itself.
    private fun differs(before: Any?, after: Any?): Boolean = if (before is String) before != after else before !== after

    /**
     * [scrubValue] over an event's contexts, except [TRACE_CONTEXT]: the SDK fills that one itself, and its
     * `trace_id` is 32 hex characters, which [scrub] would take for a key.
     */
    fun scrubContexts(contexts: Map<String, Any>): Map<String, Any> {
        val keys = UniqueKeys()
        val scrubbed = LinkedHashMap<String, Any>()
        contexts.forEach { (name, value) ->
            scrubbed[keys.claim(scrub(name))] = if (name == TRACE_CONTEXT) value else scrubValue(value) ?: value
        }
        return scrubbed
    }

    /** An event's tags with keys and values scrubbed; two keys that scrub to the same name both survive, suffixed as in [scrubValue]. */
    fun scrubTags(tags: Map<String, String>): Map<String, String> {
        val keys = UniqueKeys()
        val scrubbed = LinkedHashMap<String, String>()
        tags.forEach { (key, value) -> scrubbed[keys.claim(scrub(key))] = scrub(value) }
        return scrubbed
    }

    private const val TRACE_CONTEXT = "trace"
}
