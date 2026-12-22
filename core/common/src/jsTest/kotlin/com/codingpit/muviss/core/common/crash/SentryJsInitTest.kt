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
        assertEquals("""[{"name":"Breadcrumbs","fetch":false,"xhr":false}]""", integrationsGiven("""[{"name":"Breadcrumbs"}]"""))
    }

    @Test
    fun no_session_is_tracked_and_the_other_defaults_stay() {
        val used = integrationsGiven("""[{"name":"BrowserSession"},{"name":"GlobalHandlers"},{"name":"Breadcrumbs"}]""")

        assertEquals("""[{"name":"GlobalHandlers"},{"name":"Breadcrumbs","fetch":false,"xhr":false}]""", used)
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

    @Test
    fun an_event_is_scrubbed_at_any_depth_and_keeps_its_trace() {
        val id = "0123456789abcdef0123456789abcdef"

        val sent = eventSentFor("""{"contexts":{"a":{"b":["token=x"],"n":3,"z":null},"trace":{"trace_id":"$id"}},"extra":{"c":{"d":"$id"}}}""")

        assertEquals(
            """{"contexts":{"a":{"b":["token=[redacted]"],"n":3,"z":null},"trace":{"trace_id":"$id"}},"extra":{"c":{"d":"[redacted]"}}}""",
            sent,
        )
    }

    @Test
    fun a_breadcrumb_scrub_leaves_the_callers_own_console_argument_unchanged() {
        assertEquals(
            """{"arg":{"v":{"s":"token=x"}},"data":{"arguments":[{"v":{"s":"token=[redacted]"}}]}}""",
            scrubbedCrumbWithCallerArgument(),
        )
    }

    @Test
    fun a_circular_console_argument_is_scrubbed_without_throwing() {
        assertEquals("""{"s":"token=[redacted]","self":"[Circular]"}""", scrubbedCircularArgument())
    }

    @Test
    fun a_class_instance_console_argument_is_scrubbed_and_left_unchanged() {
        assertEquals(
            """{"instance":{"value":"token=x"},"copy":{"value":"token=[redacted]"}}""",
            scrubbedClassInstanceArgument(),
        )
    }

    @Test
    fun an_error_console_argument_has_its_message_scrubbed() {
        assertEquals("token=[redacted]", scrubbedErrorMessage())
    }

    @Test
    fun a_retained_breadcrumb_is_scrubbed_again_when_the_event_leaves() {
        assertEquals(
            """{"breadcrumbs":[{"message":"token=[redacted]"}]}""",
            eventSentFor("""{"breadcrumbs":[{"message":"token=x"}]}"""),
        )
    }
}

private fun installFakeSentry(): Unit = js(
    """(function () {
        window.Sentry = {
            breadcrumbsIntegration: function (options) { return Object.assign({ name: "Breadcrumbs" }, options); },
            init: function (options) { window.muvissSentryOptions = options; },
        };
    })()""",
)

private fun uninstallFakeSentry(): Unit = js("(function () { delete window.Sentry; delete window.muvissSentryOptions; })()")

@Suppress("UnusedParameter")
private fun integrationsGiven(defaults: String): String = js("JSON.stringify(window.muvissSentryOptions.integrations(JSON.parse(defaults)))")

@Suppress("UnusedParameter")
private fun keepsBreadcrumb(json: String): Boolean = js("window.muvissSentryOptions.beforeBreadcrumb(JSON.parse(json)) !== null")

@Suppress("UnusedParameter")
private fun eventSentFor(json: String): String = js("JSON.stringify(window.muvissSentryOptions.beforeSend(JSON.parse(json)))")

@Suppress("UnusedParameter")
private fun scrubbedCrumbWithCallerArgument(): String = js(
    """(function () {
        var arg = { v: { s: "token=x" } };
        var r = window.muvissSentryOptions.beforeBreadcrumb({ message: "m", data: { arguments: [arg] } });
        return JSON.stringify({ arg: arg, data: r.data });
    })()""",
)

@Suppress("UnusedParameter")
private fun scrubbedCircularArgument(): String = js(
    """(function () {
        var o = { s: "token=x" };
        o.self = o;
        var r = window.muvissSentryOptions.beforeBreadcrumb({ message: "m", data: { arguments: [o] } });
        return JSON.stringify(r.data.arguments[0]);
    })()""",
)

@Suppress("UnusedParameter")
private fun scrubbedClassInstanceArgument(): String = js(
    """(function () {
        function Holder() { this.value = "token=x"; }
        var h = new Holder();
        var r = window.muvissSentryOptions.beforeBreadcrumb({ message: "m", data: { arguments: [h] } });
        return JSON.stringify({ instance: h, copy: r.data.arguments[0] });
    })()""",
)

@Suppress("UnusedParameter")
private fun scrubbedErrorMessage(): String = js(
    """(function () {
        var e = new Error("token=x");
        var r = window.muvissSentryOptions.beforeBreadcrumb({ message: "m", data: { arguments: [e] } });
        return r.data.arguments[0].message;
    })()""",
)
