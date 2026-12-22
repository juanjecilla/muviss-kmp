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

    private val npmEntry = { group: String, artifact: String, licence: String ->
        val escaped = licence.replace("\"", "\\\"")
        """{"groupId": "$group", "artifactId": "$artifact", "name": "$artifact", "licenseName": "$escaped", "licenseUrl": "https://opensource.org/license/mit"}"""
    }

    private fun tail(vararg entries: String): String = listOf(
        """{"groupId": "com.schibsted", "artifactId": "schibsted-grotesk", "name": "Schibsted Grotesk (font)", "licenseName": "SIL Open Font License 1.1", "licenseUrl": "https://openfontlicense.org"}""",
        *entries,
    ).joinToString(",\n", "[\n", "\n]\n")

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
    fun an_entry_with_a_second_licence_record_and_null_url_is_read_and_checked() {
        val entry = """{"groupId": "npm", "artifactId": "sql.js@1.17.0", "name": "sql.js", "licenseName": "MIT", "licenseUrl": null, "secondLicenseName": "GPL-3.0-only"}"""
        val drift = OssNonMavenLicenses.drift(setOf("npm:sql.js@1.17.0"), tail(entry))
        assertEquals(listOf("npm:sql.js@1.17.0 (GPL-3.0-only)"), drift.disallowed)
        assertTrue(drift.missing.isEmpty())
    }

    @Test
    fun red_a_misspelt_or_missing_or_non_string_field_fails_loudly() {
        val valid = """"groupId": "npm", "artifactId": "a@1", "name": "a", "licenseName": "MIT""""
        fun failure(entry: String) =
            assertFailsWith<IllegalStateException> { OssNonMavenLicenses.entries("[$entry]") }.message.orEmpty()
        assertContains(failure("""{$valid, "secondLicenceName": "GPL"}"""), "secondLicenceName")
        assertContains(failure("""{"groupId": "npm", "name": "a", "licenseName": "MIT"}"""), "artifactId")
        assertContains(failure("""{$valid, "licenseUrl": 1}"""), "licenseUrl")
    }

    @Test
    fun the_generated_kotlin_keeps_order_and_escapes_the_strings() {
        val json = """[
            {"groupId": "b", "artifactId": "two", "name": "say \"hi\" for $5 \\ more", "licenseName": "MIT", "licenseUrl": null},
            {"groupId": "a", "artifactId": "one", "name": "n", "licenseName": "MIT", "licenseUrl": "u"}
        ]"""
        val source = OssNonMavenLicenses.kotlinSource(json, "com.example")
        val calls = source.lines().filter { it.trim().startsWith("OssLicense(") }.map { it.trim() }
        assertEquals(
            listOf(
                """OssLicense("b", "two", "say \"hi\" for \$5 \\ more", "MIT", null, null, null),""",
                """OssLicense("a", "one", "n", "MIT", "u", null, null),""",
            ),
            calls,
        )
        assertContains(source, "package com.example")
    }


    private fun sourceMap(vararg sources: String) = """{"version": 3, "sources": [${sources.joinToString { "\"$it\"" }}]}"""

    private val loader = "webpack:///../node_modules/source-map-loader/dist/node_modules"

    @Test
    fun bundled_packages_come_from_the_last_node_modules_segment() {
        val map = sourceMap(
            "$loader/@js-joda/core/dist/js-joda.esm.js",
            "$loader/ws/browser.js",
            "$loader/muviss-sqljs-worker/muviss-sqljs.worker.js",
            "webpack:///./kotlin/app.js",
        )
        assertEquals(setOf("@js-joda/core", "ws"), OssNonMavenLicenses.bundledNpmPackages(listOf(map)))
    }

    @Test
    fun the_bundle_check_ignores_the_two_entries_that_are_never_bundle_modules() {
        val json = tail(
            npmEntry("npm", "@js-joda/core@3.2.0", "MIT"),
            npmEntry("npm", "@sentry/browser@11.1.0", "MIT"),
            npmEntry("npm", "@cashapp/sqldelight-sqljs-worker@2.4.1", "Apache License 2.0"),
        )
        assertEquals(emptyList<String>(), OssNonMavenLicenses.bundleDrift(setOf("@js-joda/core"), json))
    }

    @Test
    fun red_the_bundle_check_names_a_package_on_either_side() {
        val json = tail(npmEntry("npm", "format-util@1.0.5", "MIT"))
        assertEquals(
            listOf("ws is in a web bundle and has no entry", "format-util has an entry and is in no web bundle"),
            OssNonMavenLicenses.bundleDrift(setOf("ws"), json),
        )
        assertFailsWith<IllegalArgumentException> { OssNonMavenLicenses.bundleDrift(emptySet(), json) }
    }

    @Test
    fun a_package_the_bundles_do_not_hold_needs_no_entry() {
        val keys = OssNonMavenLicenses.expectedKeys(
            npm = listOf(OssNonMavenLicenses.NpmPackage("format-util", "1.0.5")),
            sentryBrowserVersion = "11.1.0",
            sqlDelightVersion = "2.4.1",
            cocoaVersion = "9.29.2",
        )
        assertFalse(keys.any { it.startsWith("npm:format-util") })
    }
}
