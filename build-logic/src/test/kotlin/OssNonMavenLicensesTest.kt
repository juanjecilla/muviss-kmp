import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Proves the npm and Sentry Cocoa drift check (#825) goes red where it must: a runtime package with no entry, an entry
 * for a package that no longer ships, a version bump the entry was not re-verified for, and a licence outside the
 * allow-list. Fixtures are literals, so no checked-in lock or list can rot under them.
 */
class OssNonMavenLicensesTest {

    // The licence is written as Kotlin source, so a quoted name is escaped the way OssLicenses.kt escapes it.
    private val npmEntry = { group: String, artifact: String, licence: String ->
        val source = licence.replace("\"", "\\\"")
        """    OssLicense("$group", "$artifact", "$artifact", "$source", "https://opensource.org/license/mit"),"""
    }

    private fun tail(vararg entries: String): String = listOf(
        "package com.example",
        "val ossLicenses: List<OssLicense> = listOf(",
        """    OssLicense("org.slf4j", "slf4j-api", "SLF4J API Module", "MIT", "https://opensource.org/license/mit"),""",
        "    // Not a Maven dependency: the app-wide type family bundled as a Compose",
        "    // font resource in :core:designsystem.",
        """    OssLicense("com.schibsted", "schibsted-grotesk", "Schibsted Grotesk (font)", "SIL Open Font License 1.1", "https://openfontlicense.org"),""",
        *entries,
        ")",
        "",
    ).joinToString("\n")

    private fun packageJson(deps: Map<String, String>): String =
        """{"name":"app","dependencies":{${deps.entries.joinToString { """"${it.key}":"${it.value}"""" }}},"devDependencies":{"webpack":"5.0.0"}}"""

    private fun lock(vararg blocks: String): String = (listOf("# yarn lockfile v1", "") + blocks).joinToString("\n\n")

    // A lock with a range key (`ws@^8.20.0`) the lock resolves to 8.23.0, a scoped package, and a first-party file link.
    private val fixtureLock = lock(
        """"@js-joda/core@3.2.0":
  version "3.2.0"
  resolved "https://registry.yarnpkg.com/@js-joda/core/-/core-3.2.0.tgz"
  integrity sha512-x""",
        """sql.js@1.17.0:
  version "1.17.0"
  resolved "https://registry.yarnpkg.com/sql.js/-/sql.js-1.17.0.tgz"
  integrity sha512-x""",
        """ws@8.20.1, ws@8.23.0:
  version "8.23.0"
  resolved "https://registry.yarnpkg.com/ws/-/ws-8.23.0.tgz"
  integrity sha512-x
  dependencies:
    "@scope/peer" "^1.0.0"
  optionalDependencies:
    bufferutil "^4.0.1"

"@scope/peer@^1.0.0":
  version "1.2.0"
  resolved "https://registry.yarnpkg.com/@scope/peer/-/peer-1.2.0.tgz"
  integrity sha512-x""",
        """"muviss-sqljs-worker@file:../../core/database/src/webWorker":
  version "1.0.0"
  dependencies:
    sql.js "1.17.0"
    """.trimEnd(),
        """bufferutil@^4.0.1:
  version "4.0.9"
  resolved "https://registry.yarnpkg.com/bufferutil/-/bufferutil-4.0.9.tgz"
  integrity sha512-x""",
    )

    private val tailMatchingLock = tail(
        npmEntry("npm", "@js-joda/core@3.2.0", "BSD 3-Clause \"New\" or \"Revised\" License"),
        npmEntry("npm", "sql.js@1.17.0", "MIT"),
        npmEntry("npm", "ws@8.23.0", "MIT"),
        npmEntry("npm", "@scope/peer@1.2.0", "MIT"),
        npmEntry("npm", "bufferutil@4.0.9", "MIT"),
        npmEntry("npm", "@sentry/browser@11.1.0", "MIT"),
        npmEntry("npm", "@cashapp/sqldelight-sqljs-worker@2.4.1", "Apache License 2.0"),
        npmEntry("io.sentry.cocoa", "Sentry-Dynamic.xcframework@9.29.2", "MIT"),
    )

    private val expected = OssNonMavenLicenses.expectedKeys(
        npm = listOf(
            OssNonMavenLicenses.NpmPackage("@js-joda/core", "3.2.0"),
            OssNonMavenLicenses.NpmPackage("@scope/peer", "1.2.0"),
            OssNonMavenLicenses.NpmPackage("bufferutil", "4.0.9"),
            OssNonMavenLicenses.NpmPackage("sql.js", "1.17.0"),
            OssNonMavenLicenses.NpmPackage("ws", "8.23.0"),
        ),
        sentryBrowserVersion = "11.1.0",
        sqlDelightVersion = "2.4.1",
        cocoaVersion = "9.29.2",
    )

    private val webTarget = OssNonMavenLicenses.WebTarget(
        label = "web JS",
        generatedPackageJson = packageJson(
            mapOf(
                "@js-joda/core" to "3.2.0",
                "sql.js" to "1.17.0",
                "ws" to "8.20.1",
                "muviss-sqljs-worker" to "file:/repo/core/database/src/webWorker",
            ),
        ),
        yarnLock = fixtureLock,
    )

    @Test
    fun the_runtime_set_closes_over_dependencies_and_takes_the_locked_version() {
        val npm = OssNonMavenLicenses.npmRuntime(listOf(webTarget))
        assertEquals(
            listOf(
                OssNonMavenLicenses.NpmPackage("@js-joda/core", "3.2.0"),
                OssNonMavenLicenses.NpmPackage("@scope/peer", "1.2.0"),
                OssNonMavenLicenses.NpmPackage("bufferutil", "4.0.9"),
                OssNonMavenLicenses.NpmPackage("sql.js", "1.17.0"),
                OssNonMavenLicenses.NpmPackage("ws", "8.23.0"),
            ),
            npm,
        )
    }

    @Test
    fun a_first_party_file_link_is_not_listed_and_its_dependencies_still_are() {
        val npm = OssNonMavenLicenses.npmRuntime(listOf(webTarget)).map { it.name }
        assertFalse("muviss-sqljs-worker" in npm)
        assertTrue("sql.js" in npm)
    }

    @Test
    fun a_dependency_only_the_local_worker_declares_is_runtime() {
        // The worker's package.json can name a package no Gradle `npm(...)` declares; the lock still installs it.
        val lock = lock(
            """"muviss-sqljs-worker@file:../../core/database/src/webWorker":
  version "1.0.0"
  dependencies:
    worker-only "2.0.0"""",
            """worker-only@2.0.0:
  version "2.0.0"
  resolved "https://registry.yarnpkg.com/worker-only/-/worker-only-2.0.0.tgz"
  integrity sha512-x""",
        )
        val target = OssNonMavenLicenses.WebTarget(
            label = "web Wasm",
            generatedPackageJson = packageJson(mapOf("muviss-sqljs-worker" to "file:/repo/core/database/src/webWorker")),
            yarnLock = lock,
        )
        assertEquals(listOf(OssNonMavenLicenses.NpmPackage("worker-only", "2.0.0")), OssNonMavenLicenses.npmRuntime(listOf(target)))
    }

    @Test
    fun red_a_third_party_file_link_is_runtime_and_missing_without_an_entry() {
        // Only the first-party worker is exempt: a vendored `npm(name, File)` package ships third-party code.
        val lock = lock(
            """"vendored-lib@file:../../vendor/lib":
  version "3.0.0"
  dependencies:
    worker-only "2.0.0"""",
            """worker-only@2.0.0:
  version "2.0.0"
  resolved "https://registry.yarnpkg.com/worker-only/-/worker-only-2.0.0.tgz"
  integrity sha512-x""",
        )
        val target = OssNonMavenLicenses.WebTarget(
            label = "web JS",
            generatedPackageJson = packageJson(mapOf("vendored-lib" to "file:/repo/vendor/lib")),
            yarnLock = lock,
        )
        val npm = OssNonMavenLicenses.npmRuntime(listOf(target))
        assertEquals(
            listOf(OssNonMavenLicenses.NpmPackage("vendored-lib", "3.0.0"), OssNonMavenLicenses.NpmPackage("worker-only", "2.0.0")),
            npm,
        )
        val drift = OssNonMavenLicenses.drift(OssNonMavenLicenses.expectedKeys(npm, "11.1.0", "2.4.1", "9.29.2"), tailMatchingLock)
        assertContains(drift.missing, "npm:vendored-lib@3.0.0")
        assertContains(OssNonMavenLicenses.failureMessage(drift), "npm:vendored-lib@3.0.0")
    }

    @Test
    fun red_a_local_package_the_lock_does_not_record_fails_loudly() {
        val target = OssNonMavenLicenses.WebTarget(
            label = "web JS",
            generatedPackageJson = packageJson(mapOf("other-local" to "file:/repo/other")),
            yarnLock = fixtureLock,
        )
        val error = assertFailsWith<IllegalStateException> { OssNonMavenLicenses.npmRuntime(listOf(target)) }
        assertContains(error.message.orEmpty(), "other-local")
    }

    @Test
    fun optional_dependencies_are_runtime_and_devDependencies_are_not() {
        val npm = OssNonMavenLicenses.npmRuntime(listOf(webTarget)).map { it.name }
        assertTrue("bufferutil" in npm)
        assertFalse("webpack" in npm)
    }

    @Test
    fun a_root_the_lock_cannot_resolve_fails_loudly_and_names_it() {
        val target = OssNonMavenLicenses.WebTarget(
            label = "web Wasm",
            generatedPackageJson = packageJson(mapOf("new-runtime-dep" to "1.0.0")),
            yarnLock = fixtureLock,
        )
        val error = assertFailsWith<IllegalStateException> { OssNonMavenLicenses.npmRuntime(listOf(target)) }
        assertContains(error.message.orEmpty(), "new-runtime-dep@1.0.0")
    }

    @Test
    fun the_checked_in_tail_matches_the_runtime_set_and_the_pins() {
        val npm = OssNonMavenLicenses.npmRuntime(listOf(webTarget))
        val drift = OssNonMavenLicenses.drift(OssNonMavenLicenses.expectedKeys(npm, "11.1.0", "2.4.1", "9.29.2"), tailMatchingLock)
        assertTrue(drift.isEmpty, OssNonMavenLicenses.failureMessage(drift))
    }

    @Test
    fun red_a_runtime_package_with_no_entry_is_missing_and_the_message_names_it() {
        val withoutSqlJs = tail(npmEntry("npm", "ws@8.23.0", "MIT"))
        val drift = OssNonMavenLicenses.drift(expected, withoutSqlJs)
        assertContains(drift.missing, "npm:sql.js@1.17.0")
        assertFalse(drift.isEmpty)
        assertContains(OssNonMavenLicenses.failureMessage(drift), "npm:sql.js@1.17.0")
    }

    @Test
    fun red_an_entry_for_a_package_that_no_longer_ships_is_stale() {
        val withOld = tail(
            npmEntry("npm", "@js-joda/core@3.2.0", "BSD 3-Clause \"New\" or \"Revised\" License"),
            npmEntry("npm", "sql.js@1.17.0", "MIT"),
            npmEntry("npm", "ws@8.23.0", "MIT"),
            npmEntry("npm", "@scope/peer@1.2.0", "MIT"),
            npmEntry("npm", "bufferutil@4.0.9", "MIT"),
            npmEntry("npm", "@sentry/browser@11.1.0", "MIT"),
            npmEntry("npm", "@cashapp/sqldelight-sqljs-worker@2.4.1", "Apache License 2.0"),
            npmEntry("io.sentry.cocoa", "Sentry-Dynamic.xcframework@9.29.2", "MIT"),
            npmEntry("npm", "left-behind@1.0.0", "MIT"),
        )
        val drift = OssNonMavenLicenses.drift(expected, withOld)
        assertEquals(listOf("npm:left-behind@1.0.0"), drift.stale)
        assertTrue(drift.missing.isEmpty())
    }

    @Test
    fun red_a_version_bump_is_both_missing_and_stale_until_the_entry_is_reverified() {
        val bumped = OssNonMavenLicenses.expectedKeys(
            npm = listOf(OssNonMavenLicenses.NpmPackage("sql.js", "1.18.0")),
            sentryBrowserVersion = "11.1.0",
            sqlDelightVersion = "2.4.1",
            cocoaVersion = "9.29.2",
        )
        val drift = OssNonMavenLicenses.drift(bumped, tailMatchingLock)
        assertContains(drift.missing, "npm:sql.js@1.18.0")
        assertContains(drift.stale, "npm:sql.js@1.17.0")
    }

    @Test
    fun red_a_licence_outside_the_allow_list_is_refused() {
        val gpl = tail(npmEntry("npm", "sql.js@1.17.0", "GPL-3.0-only"))
        val drift = OssNonMavenLicenses.drift(setOf("npm:sql.js@1.17.0"), gpl)
        assertEquals(listOf("npm:sql.js@1.17.0 (GPL-3.0-only)"), drift.disallowed)
        assertFalse(drift.isEmpty)
    }

    @Test
    fun red_a_key_listed_twice_is_reported() {
        val twice = tail(npmEntry("npm", "sql.js@1.17.0", "MIT"), npmEntry("npm", "sql.js@1.17.0", "MIT"))
        val drift = OssNonMavenLicenses.drift(setOf("npm:sql.js@1.17.0"), twice)
        assertEquals(listOf("npm:sql.js@1.17.0"), drift.duplicated)
    }

    @Test
    fun the_schibsted_font_and_other_groups_are_outside_the_comparison() {
        val listed = OssNonMavenLicenses.listed(tailMatchingLock).map { it.key }
        assertFalse(listed.any { it.startsWith("com.schibsted") || it.startsWith("org.slf4j") })
    }

    @Test
    fun the_pins_are_read_from_the_catalogue_and_the_web_crash_backend() {
        assertEquals("9.29.2", OssNonMavenLicenses.cocoaVersion("[versions]\nsentryKmp = \"0.30.0\"\nsentryCocoa = \"9.29.2\"\n"))
        assertEquals("2.4.1", OssNonMavenLicenses.sqlDelightVersion("[versions]\nsqldelight = \"2.4.1\"\n"))
        assertEquals("11.1.0", OssNonMavenLicenses.sentryBrowserVersion("internal const val SENTRY_BROWSER_SDK_VERSION = \"11.1.0\""))
    }

    @Test
    fun red_a_commented_out_browser_sdk_pin_is_not_the_one_that_loads() {
        val live = "internal const val SENTRY_BROWSER_SDK_VERSION = \"11.2.0\""
        assertEquals(
            "11.2.0",
            OssNonMavenLicenses.sentryBrowserVersion("// was: SENTRY_BROWSER_SDK_VERSION = \"11.1.0\"\n$live"),
        )
        assertEquals(
            "11.2.0",
            OssNonMavenLicenses.sentryBrowserVersion("/* SENTRY_BROWSER_SDK_VERSION = \"11.1.0\" */\n$live"),
        )
    }

    @Test
    fun red_an_entry_commented_out_with_a_line_comment_is_missing() {
        // Kotlin drops a `//` line from the Licenses screen, so the check must not count it as covered.
        val commentedOut = tail(
            npmEntry("npm", "@js-joda/core@3.2.0", "BSD 3-Clause \"New\" or \"Revised\" License"),
            "//" + npmEntry("npm", "sql.js@1.17.0", "MIT"),
            npmEntry("npm", "ws@8.23.0", "MIT"),
            npmEntry("npm", "@scope/peer@1.2.0", "MIT"),
            npmEntry("npm", "bufferutil@4.0.9", "MIT"),
            npmEntry("npm", "@sentry/browser@11.1.0", "MIT"),
            npmEntry("npm", "@cashapp/sqldelight-sqljs-worker@2.4.1", "Apache License 2.0"),
            npmEntry("io.sentry.cocoa", "Sentry-Dynamic.xcframework@9.29.2", "MIT"),
        )
        val drift = OssNonMavenLicenses.drift(expected, commentedOut)
        assertEquals(listOf("npm:sql.js@1.17.0"), drift.missing)
        assertEquals(emptyList<String>(), drift.stale)
    }

    // A source whose tail is just the marker comment followed by [entries].
    private fun tailWithEntries(vararg entries: String): String = listOf(
        "package com.example",
        "val ossLicenses: List<OssLicense> = listOf(",
        "    // Not a Maven dependency: the app-wide type family.",
        *entries,
        ")",
        "",
    ).joinToString("\n")

    private val matchingEntries = listOf(
        npmEntry("npm", "@js-joda/core@3.2.0", "BSD 3-Clause \"New\" or \"Revised\" License"),
        npmEntry("npm", "sql.js@1.17.0", "MIT"),
        npmEntry("npm", "ws@8.23.0", "MIT"),
        npmEntry("npm", "@scope/peer@1.2.0", "MIT"),
        npmEntry("npm", "bufferutil@4.0.9", "MIT"),
        npmEntry("npm", "@sentry/browser@11.1.0", "MIT"),
        npmEntry("npm", "@cashapp/sqldelight-sqljs-worker@2.4.1", "Apache License 2.0"),
        npmEntry("io.sentry.cocoa", "Sentry-Dynamic.xcframework@9.29.2", "MIT"),
    )

    @Test
    fun red_a_tail_whose_marker_is_inside_a_block_comment_is_refused() {
        // `/*` just before the marker and `*/` after the last entry: Kotlin drops the whole tail.
        val source = listOf(
            "package com.example",
            "val ossLicenses: List<OssLicense> = listOf(",
            "    /*",
            "    // Not a Maven dependency: the app-wide type family.",
            *matchingEntries.toTypedArray(),
            "    */",
            ")",
        ).joinToString("\n")
        val error = assertFailsWith<IllegalArgumentException> { OssNonMavenLicenses.drift(expected, source) }
        assertContains(error.message.orEmpty(), "Not a Maven dependency")
    }

    @Test
    fun red_an_entry_inside_a_nested_block_comment_is_missing() {
        // Kotlin block comments nest: the first `*/` closes the inner one, so sql.js is still commented out.
        val source = tailWithEntries(
            matchingEntries[0],
            "    /* outer",
            "    /* inner */",
            matchingEntries[1],
            "    */",
            *matchingEntries.drop(2).toTypedArray(),
        )
        val drift = OssNonMavenLicenses.drift(expected, source)
        assertEquals(listOf("npm:sql.js@1.17.0"), drift.missing)
        assertEquals(emptyList<String>(), drift.stale)
    }

    @Test
    fun comment_delimiters_inside_string_literals_are_text() {
        // `/*` and `*/` in a URL or name are not a comment, so nothing between them is dropped.
        val withDelimiters = matchingEntries.toMutableList()
        withDelimiters[0] = withDelimiters[0].replace("https://opensource.org/license/mit", "https://example.org/a/*b")
        withDelimiters[3] = withDelimiters[3].replace("https://opensource.org/license/mit", "https://example.org/c*/d")
        val drift = OssNonMavenLicenses.drift(expected, tailWithEntries(*withDelimiters.toTypedArray()))
        assertTrue(drift.isEmpty, OssNonMavenLicenses.failureMessage(drift))
    }

    // matchingEntries with sql.js (index 1) written as [entry].
    private fun withSqlJs(entry: String): String =
        tailWithEntries(*matchingEntries.toMutableList().also { it[1] = entry }.toTypedArray())

    @Test
    fun an_entry_with_a_second_licence_record_is_listed() {
        val source = withSqlJs(
            """    OssLicense("npm", "sql.js@1.17.0", "sql.js", "MIT", "https://opensource.org/license/mit", "Apache License 2.0", "https://www.apache.org/licenses/LICENSE-2.0"),""",
        )
        val drift = OssNonMavenLicenses.drift(expected, source)
        assertTrue(drift.isEmpty, OssNonMavenLicenses.failureMessage(drift))
    }

    @Test
    fun red_a_second_licence_outside_the_allow_list_is_refused() {
        val source = withSqlJs(
            """    OssLicense("npm", "sql.js@1.17.0", "sql.js", "MIT", "https://opensource.org/license/mit", "GPL-3.0-only", null),""",
        )
        val drift = OssNonMavenLicenses.drift(expected, source)
        assertEquals(listOf("npm:sql.js@1.17.0 (GPL-3.0-only)"), drift.disallowed)
    }

    @Test
    fun named_arguments_in_any_order_over_several_lines_with_a_trailing_comma_are_read() {
        val source = withSqlJs(
            listOf(
                "    OssLicense(",
                "        licenseName = \"MIT\",",
                "        artifactId = \"sql.js@1.17.0\",",
                "        groupId = \"npm\",",
                "        name = \"sql.js\",",
                "        licenseUrl = null,",
                "    ),",
            ).joinToString("\n"),
        )
        val drift = OssNonMavenLicenses.drift(expected, source)
        assertTrue(drift.isEmpty, OssNonMavenLicenses.failureMessage(drift))
    }

    @Test
    fun commas_and_parentheses_inside_a_string_argument_are_text() {
        val source = withSqlJs(
            """    OssLicense("npm", "sql.js@1.17.0", "sql.js (SQLite engine, web worker)", "MIT", "https://opensource.org/license/mit"),""",
        )
        val drift = OssNonMavenLicenses.drift(expected, source)
        assertTrue(drift.isEmpty, OssNonMavenLicenses.failureMessage(drift))
    }

    @Test
    fun whitespace_or_a_comment_between_the_name_and_its_parenthesis_is_still_a_call() {
        for (gap in listOf(" ", "/* note */", " \t/* a */ ")) {
            val source = withSqlJs("""    OssLicense$gap("npm", "sql.js@1.17.0", "sql.js", "MIT", null),""")
            val drift = OssNonMavenLicenses.drift(expected, source)
            assertTrue(drift.isEmpty, "gap '$gap': " + OssNonMavenLicenses.failureMessage(drift))
        }
    }

    @Test
    fun red_a_call_hidden_behind_a_gap_still_counts_as_a_duplicate() {
        val source = tailWithEntries(
            *matchingEntries.toTypedArray(),
            """    OssLicense /* again */ ("npm", "sql.js@1.17.0", "sql.js", "MIT", null),""",
        )
        assertEquals(listOf("npm:sql.js@1.17.0"), OssNonMavenLicenses.drift(expected, source).duplicated)
    }

    @Test
    fun red_the_name_in_the_tail_without_a_call_fails_loudly() {
        val source = tailWithEntries(*matchingEntries.toTypedArray()) + "val type = OssLicense::class\n"
        val error = assertFailsWith<IllegalStateException> { OssNonMavenLicenses.drift(expected, source) }
        assertContains(error.message.orEmpty(), "OssLicense::class")
    }

    @Test
    fun red_an_empty_argument_before_the_last_fails_loudly() {
        val source = withSqlJs("""    OssLicense("npm", , "sql.js@1.17.0", "sql.js", "MIT", null),""")
        val error = assertFailsWith<IllegalStateException> { OssNonMavenLicenses.drift(expected, source) }
        assertContains(error.message.orEmpty(), "empty argument")
    }

    @Test
    fun a_longer_identifier_that_contains_the_name_is_not_a_call() {
        val source = tailWithEntries(*matchingEntries.toTypedArray()) +
            "val a = MyOssLicense(\"npm\", \"x@1\", \"x\", \"MIT\", null)\nval b = OssLicenseRow(\"npm\", \"y@1\", \"y\", \"MIT\", null)\n"
        val drift = OssNonMavenLicenses.drift(expected, source)
        assertTrue(drift.isEmpty, OssNonMavenLicenses.failureMessage(drift))
    }

    @Test
    fun the_call_name_inside_a_string_is_not_an_entry() {
        val source = tailWithEntries(*matchingEntries.toTypedArray()) + "val note = \"spelled OssLicense(npm) in prose\"\n"
        val drift = OssNonMavenLicenses.drift(expected, source)
        assertTrue(drift.isEmpty, OssNonMavenLicenses.failureMessage(drift))
    }

    @Test
    fun red_an_argument_that_is_not_a_string_literal_fails_loudly() {
        val source = withSqlJs("""    OssLicense("npm", SQL_JS_ARTIFACT, "sql.js", "MIT", null),""")
        val error = assertFailsWith<IllegalStateException> { OssNonMavenLicenses.drift(expected, source) }
        assertContains(error.message.orEmpty(), "SQL_JS_ARTIFACT")
    }

    @Test
    fun an_escaped_quote_does_not_end_the_string() {
        // Were `\"` read as the end of the name, the `//` of the URL after it would look like a line comment.
        val entries = matchingEntries.toMutableList()
        entries[1] = """    OssLicense("npm", "sql.js@1.17.0", "sql.js \"wasm", "MIT", "https://opensource.org/license/mit"),"""
        val drift = OssNonMavenLicenses.drift(expected, tailWithEntries(*entries.toTypedArray()))
        assertTrue(drift.isEmpty, OssNonMavenLicenses.failureMessage(drift))
    }

    @Test
    fun the_marker_inside_kdoc_or_a_string_is_not_the_tail() {
        val source = listOf(
            "/** // Not a Maven dependency, in KDoc. */",
            "val note = \"// Not a Maven dependency, in a string\"",
            npmEntry("npm", "left-behind@1.0.0", "MIT"),
            tailWithEntries(*matchingEntries.toTypedArray()),
        ).joinToString("\n")
        val drift = OssNonMavenLicenses.drift(expected, source)
        assertTrue(drift.isEmpty, OssNonMavenLicenses.failureMessage(drift))
    }

    @Test
    fun a_project_with_no_native_package_manager_files_has_nothing_unattributed() {
        val ios = createTempDirectory("ios").toFile()
        try {
            File(ios, "iosApp.xcodeproj").mkdirs()
            File(ios, "iosApp.xcodeproj/project.pbxproj").writeText("// !\$*UTF8*\$!\n{ objects = { }; }\n")
            assertEquals(emptyList<String>(), OssNonMavenLicenses.unattributedNativePackages(ios))
        } finally {
            ios.deleteRecursively()
        }
    }

    @Test
    fun red_a_swift_package_added_to_the_ios_project_is_reported() {
        val ios = createTempDirectory("ios").toFile()
        try {
            File(ios, "iosApp.xcodeproj").mkdirs()
            File(ios, "iosApp.xcodeproj/project.pbxproj").writeText(
                "{ objects = { 1 = { isa = XCRemoteSwiftPackageReference; }; }; }",
            )
            val resolved = File(ios, "iosApp.xcodeproj/project.xcworkspace/xcshareddata/swiftpm/Package.resolved")
            resolved.parentFile.mkdirs()
            resolved.writeText("{}")
            val findings = OssNonMavenLicenses.unattributedNativePackages(ios)
            assertContains(findings, "iosApp.xcodeproj/project.pbxproj (XCRemoteSwiftPackageReference)")
            assertContains(findings, "iosApp.xcodeproj/project.xcworkspace/xcshareddata/swiftpm/Package.resolved")
        } finally {
            ios.deleteRecursively()
        }
    }

    @Test
    fun red_a_cocoapods_podfile_is_reported() {
        val ios = createTempDirectory("ios").toFile()
        try {
            File(ios, "Podfile").writeText("pod 'Something'\n")
            assertEquals(listOf("Podfile"), OssNonMavenLicenses.unattributedNativePackages(ios))
        } finally {
            ios.deleteRecursively()
        }
    }
}
