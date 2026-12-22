import java.io.File

/**
 * The runtime dependencies licensee cannot see (#825): the npm packages the web bundle ships and the iOS native SDK the
 * app links. licensee reads Maven artifacts only, so `OssLicenses.kt`'s generated entries never name them.
 *
 * The entries are data, in `feature/settings/domain/oss-non-maven.json` (#1526). That one file is read by this object for
 * the check and for the Kotlin list `:feature:settings:domain` generates from it ([kotlinSource]), so what is checked is
 * what the screen shows.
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
 * Each expected package is an entry in the data file with its version in the artifact id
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

    /**
     * Declared runtime packages that neither production bundle holds (#1282), so About > Licenses does not list them:
     * `format-util` is only used by `kotlin-web-helpers`, a dev tool. `verifyWebBundleLicenses` reads the built bundles
     * and fails if one of these appears in them.
     */
    val NOT_BUNDLED_PACKAGES: Set<String> = setOf("format-util")

    /** The licence names an entry may carry: the classes `muviss.licensee` allows for every target. */
    val ALLOWED_LICENCES: Set<String> = setOf("Apache License 2.0", "MIT", "BSD 3-Clause \"New\" or \"Revised\" License")

    /** One npm package as the lock installs it. */
    data class NpmPackage(val name: String, val version: String)

    /** One web target: the `dependencies` of its generated package.json, and the checked-in yarn lock it installs from. */
    class WebTarget(val label: String, val generatedPackageJson: String, val yarnLock: String)

    /** One entry of the data file: `OssLicense`'s constructor arguments. */
    data class Entry(
        val groupId: String,
        val artifactId: String,
        val name: String,
        val licenseName: String,
        val licenseUrl: String?,
        val secondLicenseName: String? = null,
        val secondLicenseUrl: String? = null,
    ) {
        val key: String get() = "$groupId:$artifactId"
        val licences: List<String> get() = listOfNotNull(licenseName, secondLicenseName)
    }

    /**
     * What the data file must say, and what it says. [missing] and [stale] are `group:artifact` keys; [disallowed] names the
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
        npm.filterNot { it.name in NOT_BUNDLED_PACKAGES }.forEach { add("$NPM_GROUP:${it.name}@${it.version}") }
        add("$NPM_GROUP:$SENTRY_BROWSER_PACKAGE@$sentryBrowserVersion")
        add("$NPM_GROUP:$SQLDELIGHT_WORKER_PACKAGE@$sqlDelightVersion")
        add("$COCOA_GROUP:$COCOA_ARTIFACT@$cocoaVersion")
    }

    private val REQUIRED_FIELDS = listOf("groupId", "artifactId", "name", "licenseName")
    private val OPTIONAL_FIELDS = listOf("licenseUrl", "secondLicenseName", "secondLicenseUrl")

    /**
     * Every entry of the data file, in file order. It is strict: an unknown field, a missing required one or a value that
     * is not a string (or `null`, for an optional one) fails, naming it, so a misspelt field never drops a licence.
     */
    fun entries(json: String): List<Entry> {
        val root = groovy.json.JsonSlurper().parseText(json) as? List<*>
            ?: error("oss-non-maven.json must hold a JSON array of entries")
        return root.map { element ->
            val fields = element as? Map<*, *> ?: error("an entry in oss-non-maven.json is not an object: $element")
            val unknown = fields.keys - (REQUIRED_FIELDS + OPTIONAL_FIELDS).toSet()
            check(unknown.isEmpty()) { "unknown field(s) ${unknown.joinToString()} in oss-non-maven.json: $fields" }
            fun optional(name: String): String? = fields[name]?.let {
                it as? String ?: error("$name is not a string in oss-non-maven.json: $fields")
            }
            fun required(name: String): String = optional(name) ?: error("an entry in oss-non-maven.json has no $name: $fields")
            Entry(
                groupId = required("groupId"),
                artifactId = required("artifactId"),
                name = required("name"),
                licenseName = required("licenseName"),
                licenseUrl = optional("licenseUrl"),
                secondLicenseName = optional("secondLicenseName"),
                secondLicenseUrl = optional("secondLicenseUrl"),
            )
        }
    }

    /** The entries this check owns: the npm and Sentry Cocoa groups. Others (the bundled font) are listed, not compared. */
    fun listed(json: String): List<Entry> = entries(json).filter { it.groupId in setOf(NPM_GROUP, COCOA_GROUP) }

    /** The Kotlin file holding [entries] as `nonMavenOssLicenses`, in file order. */
    fun kotlinSource(json: String, packageName: String): String {
        fun literal(value: String?) = value?.let { OssLicensesList.kotlinString(it) } ?: "null"
        val lines = entries(json).map { entry ->
            val arguments = listOf(
                entry.groupId,
                entry.artifactId,
                entry.name,
                entry.licenseName,
                entry.licenseUrl,
                entry.secondLicenseName,
                entry.secondLicenseUrl,
            )
            "    OssLicense(${arguments.joinToString { literal(it) }}),"
        }
        return buildString {
            appendLine("package $packageName")
            appendLine()
            appendLine("// Generated from oss-non-maven.json (#1526). Do not edit.")
            appendLine("internal val nonMavenOssLicenses: List<OssLicense> = listOf(")
            lines.forEach { appendLine(it) }
            appendLine(")")
        }
    }

    /** Compares the owned entries of the data file with [expected] both ways, and checks each entry's licence. */
    fun drift(expected: Set<String>, json: String): Drift {
        val listed = listed(json)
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
            "Add or correct the entries in feature/settings/domain/oss-non-maven.json, verifying each licence from the " +
            "package itself (docs/RELEASING.md item 6)."
    }

    /**
     * The npm packages whose code a production bundle holds, from the `sources` of its source maps: the segment after
     * the last `node_modules/` (webpack prefixes the loader's own path). The first-party worker is left out.
     */
    fun bundledNpmPackages(sourceMaps: List<String>): Set<String> = sourceMaps.flatMap { map ->
        val root = groovy.json.JsonSlurper().parseText(map) as Map<*, *>
        (root["sources"] as? List<*>).orEmpty().mapNotNull { source ->
            val path = (source as String).substringAfterLast("node_modules/", "")
            if (path.isEmpty()) return@mapNotNull null
            val segments = path.split('/')
            if (path.startsWith("@")) segments.take(2).joinToString("/") else segments.first()
        }
    }.toSet() - FIRST_PARTY_WORKER_PACKAGE

    /**
     * What the built web bundles contradict (#1282): a bundled package with no entry, and an npm entry for a package no
     * bundle holds. The Sentry SDK (a CDN script) and the upstream SQLDelight worker (vendored as ours) are never npm
     * modules of the bundle, so their entries are not expected there. Empty when the list agrees with the bundles.
     */
    fun bundleDrift(bundled: Set<String>, json: String): List<String> {
        require(bundled.isNotEmpty()) { "the web bundles' source maps name no npm package; were they built with source maps?" }
        val listed = listed(json)
            .filter { it.groupId == NPM_GROUP }
            .map { it.artifactId.substringBeforeLast('@') }
            .toSet() - setOf(SENTRY_BROWSER_PACKAGE, SQLDELIGHT_WORKER_PACKAGE)
        return (bundled - listed).sorted().map { "$it is in a web bundle and has no entry" } +
            (listed - bundled).sorted().map { "$it has an entry and is in no web bundle" }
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
        Regex("""SENTRY_BROWSER_SDK_VERSION\s*=\s*"([^"]+)"""").find(withoutComments(webCrashBackendSource))?.groupValues?.get(1)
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
     * [source] with every comment blanked to spaces (newlines kept). Comment delimiters inside a `"…"` string are text,
     * and block comments nest, as Kotlin's do. Not a Kotlin lexer: it does not understand raw strings or char literals.
     */
    private fun withoutComments(source: String): String {
        val out = StringBuilder(source)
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
                    comment = true
                    step = source.indexOf('\n', i).let { if (it < 0) source.length else it } - i
                }
                source[i] == '"' -> inString = true
            }
            val end = minOf(i + step, source.length)
            if (comment) (i until end).filter { out[it] != '\n' }.forEach { out[it] = ' ' }
            i = end
        }
        return out.toString()
    }

    /** `name spec` or `"@scope/name" "spec"` as a pair; the spec is unquoted. */
    private fun String.splitName(): Pair<String, String> {
        val nameEnd = if (startsWith("\"")) indexOf('"', 1) + 1 else indexOf(' ')
        val name = substring(0, nameEnd).removeSurrounding("\"")
        val spec = substring(nameEnd).trim().removeSurrounding("\"")
        return name to spec
    }
}
