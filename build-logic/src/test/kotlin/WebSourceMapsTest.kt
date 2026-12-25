import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The web source map upload (#161). What it sends has to match what the browser SDK reports as `release` and `dist`
 * (`MuvissCrashReporting.releaseOf`, web's namespace is the application id), or Sentry cannot pair a trace with its map.
 */
class WebSourceMapsTest {

    @Test
    fun the_release_is_the_application_id_name_and_code_the_runtime_reports() {
        assertEquals("com.codingpit.muviss@1.4.0+1040000", WebSourceMaps.releaseOf("1.4.0", 1_040_000))
    }

    @Test
    fun a_dev_version_name_with_a_plus_is_kept_whole() {
        assertEquals("com.codingpit.muviss@0.1.0-dev.12+abc1234+12", WebSourceMaps.releaseOf("0.1.0-dev.12+abc1234", 12))
    }

    @Test
    fun nothing_uploads_unless_the_token_the_org_and_the_project_are_all_present() {
        assertTrue(WebSourceMaps.isConfigured("token", "org", "project"))
        assertFalse(WebSourceMaps.isConfigured(null, "org", "project"))
        assertFalse(WebSourceMaps.isConfigured("token", null, "project"))
        assertFalse(WebSourceMaps.isConfigured("token", "org", null))
        assertFalse(WebSourceMaps.isConfigured("", "org", "project"))
        assertFalse(WebSourceMaps.isConfigured("token", " ", "project"))
    }

    @Test
    fun the_command_names_the_release_the_dist_and_the_site_root_and_never_carries_the_token() {
        val args = WebSourceMaps.uploadArguments(org = "o", project = "p", release = "r@1+2", dist = 2, directory = "/dist")

        assertEquals(
            listOf("sentry-cli", "sourcemaps", "upload", "--org", "o", "--project", "p", "--release", "r@1+2", "--dist", "2", "--url-prefix", "~/", "/dist"),
            args,
        )
    }

    @Test
    fun only_a_directory_with_a_map_in_it_is_worth_uploading() {
        assertTrue(WebSourceMaps.hasMaps(listOf("index.html", "webApp.js", "webApp.js.map")))
        assertFalse(WebSourceMaps.hasMaps(listOf("index.html", "webApp.js")))
    }
}
