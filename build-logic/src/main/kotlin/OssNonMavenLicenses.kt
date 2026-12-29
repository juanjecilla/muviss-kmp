import java.io.File

/**
 * The runtime dependencies licensee cannot see (#825): the npm packages the web bundle ships and the iOS native SDK the
 * app links. licensee reads Maven artifacts only, so `OssLicenses.kt`'s generated section never names them.
 *
 * What is checked, and against what:
 * - **npm**: the packages each web target (JS and Wasm) runs, from the `dependencies` of the package.json Kotlin/JS
 *   generates for `:app:webApp` (its runtime declarations; the first-party worker's `file:` link is not listed, its own dependencies are; any other `file:` package is listed like a registry one), closed over the
 *   checked-in yarn lock of that target. A lock entry's own `version` is what is installed: a lock key may name a
 *   range the lock resolves to a later version, and the entry must say which one, so the check uses that.
 * - **Sentry's browser SDK**: the CDN bundle `WebCrashBackend` loads, pinned by `SENTRY_BROWSER_SDK_VERSION`.
 * - **SQLDelight's web worker**: `muviss-sqljs-worker` is a fork of `@cashapp/sqldelight-sqljs-worker`, vendored at the
 *   SQLDelight version `gradle/libs.versions.toml` pins, so that upstream's Apache-2.0 entry is listed too.
 * - **iOS**: Sentry Cocoa, the only native SDK, fetched by `:app:shared`'s `sentryCocoa` configuration at the version
 *   `gradle/libs.versions.toml` pins. The app has no Swift Package Manager or CocoaPods dependencies (checked in
 *   `app/iosApp`'s project file and the absence of a Podfile); [unattributedNativePackages] fails the build if either
 *   appears.
 *
 * Each expected package is an entry in the hand-written tail of `OssLicenses.kt` with its version in the artifact id
 * (`npm:sql.js@1.17.0`), so a version bump is a drift to re-verify, the way a regenerated Maven report is. The licence
 * text in an entry is verified from the package itself when it is written: this check cannot fetch it, and it refuses a
 * licence outside [ALLOWED_LICENCES] (the same classes `muviss.licensee` allows, so BSD-3-Clause is accepted there and
 * is reported in the PR that adds one).
 */
object OssNonMavenLicenses {
    const val NPM_GROUP = "npm"
    const val COCOA_GROUP = "io.sentry.cocoa"
    const val COCOA_ARTIFACT = "Sentry-Dynamic.xcframework"
    const val SENTRY_BROWSER_PACKAGE = "@sentry/browser"
    const val SQLDELIGHT_WORKER_PACKAGE = "@cashapp/sqldelight-sqljs-worker"

    /** Our fork of [SQLDELIGHT_WORKER_PACKAGE], linked as a `file:` package: the one local package that is not third-party. */
    const val FIRST_PARTY_WORKER_PACKAGE = "muviss-sqljs-worker"

    /** The licence names an entry may carry: the classes `muviss.licensee` allows for every target. */
    val ALLOWED_LICENCES: Set<String> = setOf("Apache License 2.0", "MIT", "BSD 3-Clause \"New\" or \"Revised\" License")

    private const val TAIL_HEADER = "// Not a Maven dependency"

    /** One npm package as the lock installs it. */
    data class NpmPackage(val name: String, val version: String)

    /** One web target: the `dependencies` of its generated package.json, and the checked-in yarn lock it installs from. */
    class WebTarget(val label: String, val generatedPackageJson: String, val yarnLock: String)

    /** One entry in the hand-written tail that this check compares, in the file's own spelling: its key and every licence. */
    data class Listed(val key: String, val licences: List<String>)

    /**
     * What the tail must say, and what it says. [missing] and [stale] are `group:artifact` keys; [disallowed] names the
     * entries whose licence is outside [ALLOWED_LICENCES]; [duplicated] are keys listed twice.
     */
    data class Drift(
        val missing: List<String>,
        val stale: List<String>,
        val duplicated: List<String>,
        val disallowed: List<String>,
    ) {
        val isEmpty: Boolean get() = missing.isEmpty() && stale.isEmpty() && duplicated.isEmpty() && disallowed.isEmpty()
    }

    /** `OssLicense`'s constructor parameters in declaration order: what a positional argument binds to. */
    private val OSS_LICENSE_PARAMETERS =
        listOf("groupId", "artifactId", "name", "licenseName", "licenseUrl", "secondLicenseName", "secondLicenseUrl")

    private const val OSS_LICENSE = "OssLicense"

    private val namedArgument = Regex("""^([A-Za-z_]\w*)\s*=\s*([\s\S]*)$""")

    /**
     * The npm packages every target runs, deduplicated, sorted. The first-party worker's `file:` link
     * ([FIRST_PARTY_WORKER_PACKAGE]) is not third-party code and is not listed, but its own dependencies are. Any other
     * `file:` package (a vendored `npm(name, File)`) is third-party code and is listed at its lock version, so it needs an
     * entry like a registry one. A `file:` link's dependencies are recorded under its lock entry, whose key spells the
     * path relative to the lock rather than as the generated package.json does, so it is found by name.
     */
    fun npmRuntime(targets: List<WebTarget>): List<NpmPackage> {
        val installed = linkedSetOf<NpmPackage>()
        for (target in targets) {
            val lock = parseYarnLock(target.yarnLock)
            val queue = ArrayDeque<Pair<String, String>>()
            packageJsonDependencies(target.generatedPackageJson).forEach { (name, spec) ->
                val key = if (spec.startsWith("file:")) lock.keys.firstOrNull { it.startsWith("$name@file:") } else null
                queue.add(name to (key?.removePrefix("$name@") ?: spec))
            }
            val seen = mutableSetOf<String>()
            while (queue.isNotEmpty()) {
                val (name, spec) = queue.removeFirst()
                if (!seen.add("$name@$spec")) continue
                val entry = lock["$name@$spec"]
                    ?: error("${target.label}: the yarn lock has no entry for $name@$spec, which the generated package.json needs")
                if (!(entry.file && name == FIRST_PARTY_WORKER_PACKAGE)) installed += NpmPackage(name, entry.version)
                entry.dependencies.forEach { (depName, depSpec) -> queue.add(depName to depSpec) }
            }
        }
        return installed.sortedWith(compareBy({ it.name }, { it.version }))
    }

    /**
     * Every `group:artifact` key the runtime must have an entry for: the npm set, the Sentry browser bundle, the upstream
     * SQLDelight worker that `muviss-sqljs-worker` forks (at SQLDelight's own version), and Sentry Cocoa.
     */
    fun expectedKeys(
        npm: List<NpmPackage>,
        sentryBrowserVersion: String,
        sqlDelightVersion: String,
        cocoaVersion: String,
    ): Set<String> = buildSet {
        npm.forEach { add("$NPM_GROUP:${it.name}@${it.version}") }
        add("$NPM_GROUP:$SENTRY_BROWSER_PACKAGE@$sentryBrowserVersion")
        add("$NPM_GROUP:$SQLDELIGHT_WORKER_PACKAGE@$sqlDelightVersion")
        add("$COCOA_GROUP:$COCOA_ARTIFACT@$cocoaVersion")
    }

    /**
     * The entries of the hand-written tail that this check owns: the npm and Sentry Cocoa groups, in file order. Only
     * what Kotlin compiles counts: the tail starts at the first [TAIL_HEADER] line comment that is live code, and
     * commented-out entries are not listed (see [withoutComments]). Each `OssLicense(…)` call is read by its argument
     * list (see [ossLicenseCalls]), so positional or named arguments, line breaks and a trailing comma are all read, and
     * both licence records count.
     */
    fun listed(source: String): List<Listed> {
        val (code, marker) = withoutComments(source)
        require(marker >= 0) { "OssLicenses.kt lost its hand-written tail marker ($TAIL_HEADER), or it is commented out" }
        return ossLicenseCalls(code.substring(marker)).map { call ->
            fun required(parameter: String) = call[parameter] ?: error("an OssLicense entry in the tail has no $parameter: $call")
            Listed(
                key = "${required("groupId")}:${required("artifactId")}",
                licences = listOfNotNull(required("licenseName"), call["secondLicenseName"]),
            )
        }.filter { it.key.substringBefore(':') in setOf(NPM_GROUP, COCOA_GROUP) }
    }

    /**
     * Each `OssLicense(…)` call in [code] (comments already blanked), as parameter name to value. The name is matched as
     * a whole identifier outside strings, and whitespace (a blanked comment included) may separate it from its `(`. The
     * arguments are split at commas outside strings; a positional one binds by its index, a named one by its name.
     *
     * Nothing it cannot read is skipped: the name not followed by `(`, an argument that is not a string literal or
     * `null` (a constant, an expression), or an unknown parameter fails the check, naming what it found.
     */
    private fun ossLicenseCalls(code: String): List<Map<String, String?>> {
        val calls = mutableListOf<Map<String, String?>>()
        fun identifierAt(index: Int) = index in code.indices && code[index].isJavaIdentifierPart()
        var i = 0
        while (i < code.length) {
            when {
                code[i] == '"' -> i = code.stringEnd(i)
                code.startsWith(OSS_LICENSE, i) && !identifierAt(i - 1) && !identifierAt(i + OSS_LICENSE.length) -> {
                    val open = (i + OSS_LICENSE.length until code.length).firstOrNull { !code[it].isWhitespace() }
                    check(open != null && code[open] == '(') {
                        "the OssLicenses.kt tail names $OSS_LICENSE without calling it: " +
                            code.substring(i, minOf(code.length, i + 40)).lineSequence().first()
                    }
                    val (arguments, end) = callArguments(code, open + 1)
                    calls += arguments.withIndex().associate { (index, argument) ->
                        val named = namedArgument.find(argument)?.groupValues
                        val parameter = (named?.get(1) ?: OSS_LICENSE_PARAMETERS.getOrNull(index))
                            ?.takeIf { it in OSS_LICENSE_PARAMETERS }
                            ?: error("OssLicense has no parameter for argument $argument")
                        parameter to literalOrNull(named?.get(2) ?: argument)
                    }
                    i = end
                }
                else -> i++
            }
        }
        return calls
    }

    /** The trimmed top-level arguments of the call whose `(` ends just before [start], and the index past its `)`. */
    private fun callArguments(code: String, start: Int): Pair<List<String>, Int> {
        val arguments = mutableListOf<String>()
        var argumentStart = start
        var i = start
        while (i < code.length) {
            val c = code[i]
            when {
                c == '"' -> i = code.stringEnd(i) - 1
                // No bracket nesting: a call or collection as an argument is not a literal and fails anyway.
                c == ',' || c == ')' -> {
                    arguments += code.substring(argumentStart, i).trim()
                    argumentStart = i + 1
                    if (c == ')') {
                        // A trailing comma leaves one empty argument before the `)`; an empty one elsewhere is not Kotlin.
                        if (arguments.last().isEmpty()) arguments.removeAt(arguments.lastIndex)
                        check(arguments.none { it.isEmpty() }) { "an OssLicense call in the tail has an empty argument" }
                        return arguments to i + 1
                    }
                }
            }
            i++
        }
        error("an OssLicense( call in the tail is never closed")
    }

    /** `null`, or the value of one whole `"…"` literal; anything else fails, naming it. */
    private fun literalOrNull(argument: String): String? = when {
        argument == "null" -> null
        argument.startsWith("\"") && argument.stringEnd(0) == argument.length -> kotlinLiteralValue(argument)
        else -> error("an OssLicense argument in the tail is not a string literal or null: $argument")
    }

    /** The index just past the `"…"` literal that opens at [start]: a `\` escapes the next character. */
    private fun String.stringEnd(start: Int): Int {
        var i = start + 1
        while (i < length && this[i] != '"') i += if (this[i] == '\\') 2 else 1
        return minOf(i + 1, length)
    }

    /** Compares the owned tail entries with [expected] both ways, and checks each entry's licence. */
    fun drift(expected: Set<String>, source: String): Drift {
        val listed = listed(source)
        val keys = listed.map { it.key }
        return Drift(
            missing = (expected - keys.toSet()).sorted(),
            stale = (keys.toSet() - expected).sorted(),
            duplicated = keys.groupingBy { it }.eachCount().filterValues { it > 1 }.keys.sorted(),
            disallowed = listed.flatMap { entry ->
                entry.licences.filter { it !in ALLOWED_LICENCES }.map { "${entry.key} ($it)" }
            }.sorted(),
        )
    }

    /** The message the `verifyOssLicenses` check fails with. */
    fun failureMessage(drift: Drift): String {
        val parts = buildList {
            if (drift.missing.isNotEmpty()) {
                add("no entry for the ${drift.missing.size} runtime package(s) the web bundle or the iOS build ships: ${drift.missing.joinToString()}")
            }
            if (drift.stale.isNotEmpty()) {
                add("${drift.stale.size} entry(ies) for packages that no longer ship (or whose version moved): ${drift.stale.joinToString()}")
            }
            if (drift.duplicated.isNotEmpty()) add("listed more than once: ${drift.duplicated.joinToString()}")
            if (drift.disallowed.isNotEmpty()) {
                add("licence outside ${ALLOWED_LICENCES.joinToString()}: ${drift.disallowed.joinToString()}")
            }
        }
        return "About > Licenses does not cover the npm and iOS runtime dependencies: ${parts.joinToString("; ")}. " +
            "Add or correct the entries in the hand-written tail of OssLicenses.kt, verifying each licence from the " +
            "package itself (docs/RELEASING.md item 6)."
    }

    /** The files that declare a native package manager (SwiftPM, CocoaPods, Carthage) under the iOS project directory. */
    private val NATIVE_PACKAGE_FILE_NAMES = setOf("Package.resolved", "Podfile", "Podfile.lock", "Cartfile", "Cartfile.resolved")

    /** The `project.pbxproj` markers of a Swift package reference or product dependency. */
    private val SWIFT_PACKAGE_MARKERS = listOf("XCRemoteSwiftPackageReference", "XCLocalSwiftPackageReference", "XCSwiftPackageProductDependency")

    /**
     * Native package-manager declarations under [iosDir], as paths relative to it. The iOS app's native SDKs are fetched
     * by Gradle, so this list must stay empty: a SwiftPM or CocoaPods dependency would ship code that [expectedKeys]
     * does not name, and the check would pass it silently. Build output is skipped.
     */
    fun unattributedNativePackages(iosDir: File): List<String> {
        if (!iosDir.isDirectory) return emptyList()
        val findings = mutableListOf<String>()
        iosDir.walkTopDown()
            .onEnter { it.name != "DerivedData" && it.name != "build" }
            .filter { it.isFile }
            .forEach { file ->
                val relative = file.relativeTo(iosDir).invariantSeparatorsPath
                when {
                    file.name in NATIVE_PACKAGE_FILE_NAMES -> findings += relative
                    file.name == "project.pbxproj" -> {
                        val text = file.readText()
                        SWIFT_PACKAGE_MARKERS.filter { it in text }.forEach { findings += "$relative ($it)" }
                    }
                }
            }
        return findings.sorted()
    }

    /** `sqldelight` from the version catalogue: the version the vendored worker was taken from (`sqldelightVersion`). */
    fun sqlDelightVersion(versionsToml: String): String =
        Regex("""(?m)^sqldelight\s*=\s*"([^"]+)"""").find(versionsToml)?.groupValues?.get(1)
            ?: error("gradle/libs.versions.toml pins no sqldelight version")

    /** `sentryCocoa` from the version catalogue. */
    fun cocoaVersion(versionsToml: String): String =
        Regex("""(?m)^sentryCocoa\s*=\s*"([^"]+)"""").find(versionsToml)?.groupValues?.get(1)
            ?: error("gradle/libs.versions.toml pins no sentryCocoa version")

    /**
     * `SENTRY_BROWSER_SDK_VERSION` from `WebCrashBackend.kt`, the version of the CDN bundle that is loaded. Comments are
     * blanked first, so a commented-out older pin is never read in place of the live one.
     */
    fun sentryBrowserVersion(webCrashBackendSource: String): String =
        Regex("""SENTRY_BROWSER_SDK_VERSION\s*=\s*"([^"]+)"""").find(withoutComments(webCrashBackendSource).first)?.groupValues?.get(1)
            ?: error("WebCrashBackend.kt declares no SENTRY_BROWSER_SDK_VERSION")

    /** The `dependencies` map of a package.json, as name to spec. Only the runtime section, never `devDependencies`. */
    @Suppress("UNCHECKED_CAST")
    fun packageJsonDependencies(packageJson: String): Map<String, String> {
        val root = groovy.json.JsonSlurper().parseText(packageJson) as Map<String, Any?>
        return (root["dependencies"] as? Map<String, Any?>).orEmpty().mapValues { it.value as String }
    }

    private class LockEntry(val version: String, val file: Boolean, val dependencies: Map<String, String>)

    /**
     * A yarn v1 lock (what Kotlin/JS writes), keyed by `name@range`, the form a dependency spec resolves through.
     * Only the fields the closure reads are kept: the version, whether it is a `file:` link, and its dependencies.
     */
    private fun parseYarnLock(text: String): Map<String, LockEntry> {
        class Draft(val keys: List<String>, var version: String? = null, val dependencies: MutableMap<String, String> = linkedMapOf())

        val drafts = mutableListOf<Draft>()
        var current: Draft? = null
        var inDependencies = false
        for (line in text.lines()) {
            if (line.isBlank() || line.startsWith("#")) continue
            if (!line.startsWith(" ")) {
                val keys = line.removeSuffix(":").split(", ").map { it.trim().removeSurrounding("\"") }
                current = Draft(keys).also { drafts += it }
                inDependencies = false
                continue
            }
            val draft = current ?: continue
            when {
                line.startsWith("    ") && inDependencies -> {
                    val (name, spec) = line.trim().splitName()
                    draft.dependencies[name] = spec
                }
                line.startsWith("  ") && !line.startsWith("   ") -> {
                    val field = line.trim()
                    inDependencies = field == "dependencies:" || field == "optionalDependencies:"
                    if (field.startsWith("version ")) draft.version = field.removePrefix("version ").trim().removeSurrounding("\"")
                }
            }
        }
        val byKey = linkedMapOf<String, LockEntry>()
        for (draft in drafts) {
            val version = requireNotNull(draft.version) { "yarn lock entry ${draft.keys.first()} has no version" }
            val entry = LockEntry(version, file = draft.keys.any { it.contains("@file:") }, dependencies = draft.dependencies)
            draft.keys.forEach { byKey[it] = entry }
        }
        return byKey
    }

    /**
     * [source] with every comment blanked to spaces (newlines and offsets kept), and the offset of the first line comment
     * that starts with [TAIL_HEADER], or -1. One pass with four states: code, `"…"` string (a `\` escapes the next
     * character), `//` comment, and `/* … */` comment, which nests as Kotlin's does. Comment delimiters inside a string
     * are text, quotes inside a comment are text.
     *
     * This is a licence-coverage guard, not a Kotlin lexer. It does not understand raw `"""` strings, char literals
     * (`'"'`) or templates with quotes inside (`"${"x"}"`); `OssLicenses.kt` uses none of them. [ossLicenseCalls]
     * reads the same `"…"` strings the same way, and one of these in an entry fails the check as an argument that is
     * not a string literal, or as a key that is missing.
     */
    private fun withoutComments(source: String): Pair<String, Int> {
        val out = StringBuilder(source)
        var marker = -1
        var inString = false
        var blockDepth = 0
        var i = 0
        while (i < source.length) {
            val pair = source.substring(i, minOf(i + 2, source.length))
            // How many characters this step consumes, and whether they are comment text to blank.
            var step = 1
            var comment = false
            when {
                inString -> {
                    if (source[i] == '\\') step = 2 else if (source[i] == '"') inString = false
                }
                blockDepth > 0 || pair == "/*" -> {
                    comment = true
                    if (pair == "/*") blockDepth++ else if (pair == "*/") blockDepth--
                    if (pair == "/*" || pair == "*/") step = 2
                }
                pair == "//" -> {
                    if (marker < 0 && source.startsWith(TAIL_HEADER, i)) marker = i
                    comment = true
                    step = source.indexOf('\n', i).let { if (it < 0) source.length else it } - i
                }
                source[i] == '"' -> inString = true
            }
            val end = minOf(i + step, source.length)
            if (comment) (i until end).filter { out[it] != '\n' }.forEach { out[it] = ' ' }
            i = end
        }
        return out.toString() to marker
    }

    /** The value of a quoted Kotlin string literal as it is written in the file (`\"` is one quote). */
    private fun kotlinLiteralValue(literal: String): String =
        literal.removeSurrounding("\"").replace("\\\"", "\"").replace("\\\\", "\\")

    /** `name spec` or `"@scope/name" "spec"` as a pair; the spec is unquoted. */
    private fun String.splitName(): Pair<String, String> {
        val nameEnd = if (startsWith("\"")) indexOf('"', 1) + 1 else indexOf(' ')
        val name = substring(0, nameEnd).removeSurrounding("\"")
        val spec = substring(nameEnd).trim().removeSurrounding("\"")
        return name to spec
    }
}
