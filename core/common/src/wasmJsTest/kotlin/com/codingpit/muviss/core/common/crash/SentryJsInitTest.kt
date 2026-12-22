package com.codingpit.muviss.core.common.crash

import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The options [SentryJs.init] hands the browser SDK, read back from a stand-in
 * `window.Sentry` (#1668): the real one comes from a CDN. Twin of the test of
 * the same name in the other web target, because `js(...)` cannot be shared.
 */
class SentryJsInitTest {

    @BeforeTest
    fun start() {
        installFakeSentry()
        SentryJs.init("https://key@o1.ingest.sentry.io/1", "test", "r", "1", { true }, CrashScrubber::scrub)
    }

    @AfterTest
    fun removeFake() = uninstallFakeSentry()

    @Test
    fun the_sdk_is_told_not_to_record_requests() {
        assertEquals("""[{"fetch":false,"xhr":false}]""", integrationsGiven())
    }

    @Test
    fun a_request_breadcrumb_is_refused_and_a_screen_one_is_kept() {
        assertFalse(keepsBreadcrumb("""{"category":"fetch","type":"http","data":{"url":"https://api.themoviedb.org/3/search/multi?query=alien"}}"""))
        assertFalse(keepsBreadcrumb("""{"category":"xhr"}"""))
        assertTrue(keepsBreadcrumb("""{"category":"navigation","type":"navigation","message":"SearchRoute"}"""))
        assertTrue(keepsBreadcrumb("""{"message":"no type or category"}"""))
    }

    @Test
    fun an_event_leaves_without_its_request_or_its_request_breadcrumbs() {
        val sent = eventSentFor(
            """{"message":"boom","request":{"url":"https://example.com/?q=alien"},"breadcrumbs":[{"category":"fetch"},{"category":"navigation"}]}""",
        )

        assertEquals("""{"message":"boom","breadcrumbs":[{"category":"navigation"}]}""", sent)
    }
}

private fun installFakeSentry(): Unit = js(
    """(function () {
        window.Sentry = {
            breadcrumbsIntegration: function (options) { return options; },
            init: function (options) { window.muvissSentryOptions = options; },
        };
    })()""",
)

private fun uninstallFakeSentry(): Unit = js("(function () { delete window.Sentry; delete window.muvissSentryOptions; })()")

private fun integrationsGiven(): String = js("JSON.stringify(window.muvissSentryOptions.integrations)")

@Suppress("UnusedParameter")
private fun keepsBreadcrumb(json: String): Boolean = js("window.muvissSentryOptions.beforeBreadcrumb(JSON.parse(json)) !== null")

@Suppress("UnusedParameter")
private fun eventSentFor(json: String): String = js("JSON.stringify(window.muvissSentryOptions.beforeSend(JSON.parse(json)))")
