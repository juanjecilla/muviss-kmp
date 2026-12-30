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
    fun an_exception_type_and_its_frame_urls_are_scrubbed() {
        assertEquals(
            """{"exception":{"values":[{"type":"token=[redacted]","value":"v","stacktrace":{"frames":[{"filename":"https://h/a.js?api_key=[redacted]","abs_path":"https://h/a.js?token=[redacted]","lineno":3},{"lineno":4}]}}]}}""",
            eventSentFor("""{"exception":{"values":[{"type":"token=x","value":"v","stacktrace":{"frames":[{"filename":"https://h/a.js?api_key=k","abs_path":"https://h/a.js?token=t","lineno":3},{"lineno":4}]}}]}}"""),
        )
    }

    @Test
    fun a_retained_breadcrumb_is_scrubbed_again_when_the_event_leaves() {
        assertEquals(
            """{"breadcrumbs":[{"message":"token=[redacted]"}]}""",
            eventSentFor("""{"breadcrumbs":[{"message":"token=x"}]}"""),
        )
    }

    @Test
    fun primitives_and_null_are_kept() {
        assertEquals("""{"n":1,"b":true,"z":null}""", scrubbedCopyOf("""({n: 1, b: true, z: null, u: undefined})"""))
    }

    @Test
    fun strings_in_arrays_are_scrubbed() {
        assertEquals("""["token=[redacted]"]""", scrubbedCopyOf("""["token=x"]"""))
    }

    @Test
    fun symbol_values_are_scrubbed_as_text() {
        assertEquals("""{"s":"Symbol(token=[redacted])"}""", scrubbedCopyOf("""({s: Symbol("token=x")})"""))
    }

    @Test
    fun symbol_keys_are_dropped() {
        assertEquals("""{"s":"a"}""", scrubbedCopyOf("""({[Symbol("token=x")]: 1, s: "a"})"""))
    }

    @Test
    fun class_instance_fields_are_scrubbed() {
        assertEquals("""{"value":"token=[redacted]"}""", scrubbedCopyOf("""new (function Holder() { this.value = "token=x"; })()"""))
    }

    @Test
    fun error_name_message_and_stack_are_scrubbed() {
        assertEquals("""{"name":"Error","message":"token=[redacted]","stack":"token=[redacted]"}""", scrubbedCopyOf("""(function () { var e = new Error("token=x"); e.stack = "token=x"; return e; })()"""))
    }

    @Test
    fun an_error_with_object_valued_fields_is_an_isolated_scrubbed_copy() {
        assertEquals(
            """{"name":{"s":"token=[redacted]"},"message":{"s":"token=[redacted]"},"stack":{"s":"token=[redacted]"}}""",
            errorWithObjectFieldsCopiedThenMutated(),
        )
    }

    @Test
    fun map_and_set_entries_are_scrubbed() {
        assertEquals("""[[["k","token=[redacted]"]],["token=[redacted]"]]""", scrubbedCopyOf("""[new Map([["k", "token=x"]]), new Set(["token=x"])]"""))
    }

    @Test
    fun regexp_fields_are_not_sent() {
        assertEquals(""""/abc/g"""", scrubbedCopyOf("""Object.assign(/abc/g, {t: "token=x"})"""))
    }

    @Test
    fun regexp_source_is_scrubbed() {
        assertEquals(""""/token=[redacted]"""", scrubbedCopyOf("""new RegExp("token=x")"""))
    }

    @Test
    fun date_is_kept_for_sentry_to_serialize() {
        assertEquals(""""1970-01-01T00:00:00.000Z"""", scrubbedCopyOf("""new Date(0)"""))
    }

    @Test
    fun function_is_named_and_its_fields_are_not_sent() {
        assertEquals(""""[Function f]"""", scrubbedCopyOf("""Object.assign(function f() {}, {t: "token=x"})"""))
    }

    @Test
    fun throwing_getter_is_marked_and_the_rest_is_scrubbed() {
        assertEquals("""{"g":"[Unreadable]","s":"token=[redacted]"}""", scrubbedCopyOf("""({get g() { throw new Error("boom"); }, s: "token=x"})"""))
    }

    @Test
    fun error_fields_from_getters_that_build_error_trees_stay_within_the_node_budget() {
        val (reads, copy) = errorGetterTreeReadsAndCopy().split(" ", limit = 2)
        assertTrue(reads.toInt() <= 10_000, "getters were read $reads times")
        assertTrue(copy.contains("[Truncated]"))
    }

    @Test
    fun error_own_fields_are_charged_to_the_node_budget_once() {
        // Node 10000 is the last one the budget allows. The Error's name/message/stack cost 3 charges through
        // the forEach, and must not cost 3 more in the for...in loop, or the loop would append a [Truncated] key
        // to an error whose every field was copied.
        val copy = scrubbedCopyOf(
            """(function () {
                var e = new Error("m");
                ["name", "message", "stack"].forEach(function (k) {
                    Object.defineProperty(e, k, { value: k === "name" ? "N" : (k === "message" ? "m" : "S"), enumerable: true, writable: true, configurable: true });
                });
                var pad = [];
                for (var i = 0; i < 9993; i++) pad.push(0);
                return {pad: pad, err: e};
            })()""",
        )

        assertTrue(copy.contains("\"message\":\"m\""))
        assertFalse(copy.contains("[Truncated]"))
    }

    @Test
    fun getter_returning_a_secret_is_scrubbed() {
        assertEquals("""{"g":"token=[redacted]"}""", scrubbedCopyOf("""({get g() { return "token=x"; }})"""))
    }

    @Test
    fun own_proto_key_is_kept_as_data() {
        assertEquals("""{"__proto__":{"t":"token=[redacted]"}}""", scrubbedCopyOf("""JSON.parse('{"__proto__":{"t":"token=x"}}')"""))
    }

    @Test
    fun null_prototype_objects_are_scrubbed() {
        assertEquals("""{"s":"token=[redacted]"}""", scrubbedCopyOf("""Object.assign(Object.create(null), {s: "token=x"})"""))
    }

    @Test
    fun frozen_objects_are_scrubbed() {
        assertEquals("""{"s":"token=[redacted]"}""", scrubbedCopyOf("""Object.freeze({s: "token=x"})"""))
    }

    @Test
    fun typed_arrays_and_promises_carry_no_text() {
        assertEquals("""[{"0":1,"1":2},{}]""", scrubbedCopyOf("""[new Uint8Array([1, 2]), new Promise(function () {})]"""))
    }

    @Test
    fun cycle_becomes_a_marker() {
        assertEquals("""{"s":"token=[redacted]","self":"[Circular]"}""", scrubbedCopyOf("""(function () { var o = {s: "token=x"}; o.self = o; return o; })()"""))
    }

    @Test
    fun shared_reference_is_copied_at_each_site() {
        assertEquals("""{"left":{"s":"token=[redacted]"},"right":{"s":"token=[redacted]"}}""", scrubbedCopyOf("""(function () { var c = {s: "token=x"}; return {left: c, right: c}; })()"""))
    }

    @Test
    fun deep_chain_is_truncated_without_sending_the_secret() {
        val copy = scrubbedCopyOf("""(function () { var o = {s: 'token=x'}; for (var i = 0; i < 60; i++) o = {c: o}; return o; })()""")
        assertTrue(copy.contains("[Truncated]"))
        assertFalse(copy.contains("token=x"))
    }

    @Test
    fun wide_array_is_truncated_at_the_node_budget() {
        val copy = scrubbedCopyOf("""Array.from({length: 10005}, function (_, i) { return {i: i}; })""")
        assertTrue(copy.contains("[Truncated]"))
        assertFalse(copy.contains("token=x"))
    }

    @Test
    fun shared_graph_of_21_levels_stays_linear() {
        assertFalse(rawTokenSurvives("""(function () { var c = {s: 'token=x'}; for (var i = 0; i < 21; i++) c = {left: c, right: c}; return c; })()"""))
    }

    @Test
    fun a_million_element_array_is_cut_at_the_node_budget() {
        val copy = scrubbedCopyOf("""Array.from({length: 1000000}, function (_, i) { return i; })""")

        assertTrue(copy.contains("[Truncated]"))
        assertTrue(copy.length < 200_000)
    }

    @Test
    fun an_object_key_is_scrubbed_as_well_as_its_value() {
        assertEquals("""{"token=[redacted]":1}""", scrubbedCopyOf("""({"token=x": 1})"""))
    }

    @Test
    fun colliding_object_keys_keep_every_entry_with_a_suffix_on_the_later_ones() {
        assertEquals(
            """{"token=[redacted]":1,"token=[redacted] #2":2,"token=[redacted] #3":3}""",
            scrubbedCopyOf("""({"token=a": 1, "token=b": 2, "token=c": 3})"""),
        )
    }

    @Test
    fun a_natural_suffix_is_never_handed_out_twice_in_an_object() {
        assertEquals(
            """{"token=[redacted]":1,"token=[redacted] #2":2,"token=[redacted] #3":3}""",
            scrubbedCopyOf("""({"token=a": 1, "token=[redacted] #2": 2, "token=b": 3})"""),
        )
    }

    @Test
    fun colliding_mechanism_data_keys_keep_both_entries() {
        assertEquals(
            """{"exception":{"values":[{"mechanism":{"data":{"token=[redacted]":1,"token=[redacted] #2":2}}}]}}""",
            eventSentFor("""{"exception":{"values":[{"mechanism":{"data":{"token=a":1,"token=b":2}}}]}}"""),
        )
    }

    @Test
    fun colliding_tag_keys_keep_both_values() {
        assertEquals(
            """{"tags":{"token=[redacted]":"first","token=[redacted] #2":"second"}}""",
            eventSentFor("""{"tags":{"token=a":"first","token=b":"second"}}"""),
        )
    }

    @Test
    fun a_date_subclass_is_copied_to_a_plain_date_so_its_own_toJSON_is_not_sent() {
        assertEquals(
            "\"1970-01-01T00:00:00.000Z\"",
            scrubbedCopyOf("""(function () { class D extends Date { toJSON() { return {t: "token=x"}; } } return new D(0); })()"""),
        )
    }

    @Test
    fun an_invalid_date_is_kept_as_null() {
        assertEquals("null", scrubbedCopyOf("""new Date(NaN)"""))
    }

    @Test
    fun inherited_entries_are_charged_to_the_budget() {
        val copy = scrubbedCopyOf("""(function () { var p = {}; for (var i = 0; i < 200000; i++) p["k" + i] = i; return Object.create(p); })()""")

        assertTrue(copy.contains("[Truncated]"))
    }

    @Test
    fun with_consent_off_no_breadcrumb_is_kept_and_no_argument_is_read() {
        SentryJs.init("https://key@o1.ingest.sentry.io/1", "test", "r", "1", { false }, CrashScrubber::scrub)

        assertFalse(keepsBreadcrumb("""{"message":"m","data":{"arguments":[1]}}"""))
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

@Suppress("UnusedParameter")
private fun errorWithObjectFieldsCopiedThenMutated(): String = js(
    """(function () {
        var e = new Error("m");
        e.name = { s: "token=x" };
        e.message = { s: "token=x" };
        e.stack = { s: "token=x" };
        var r = window.muvissSentryOptions.beforeBreadcrumb({ message: "m", data: { arguments: [e] } });
        e.name.s = "plain"; e.message.s = "plain"; e.stack.s = "plain";
        return JSON.stringify(r.data.arguments[0]);
    })()""",
)

@Suppress("UnusedParameter")
private fun errorGetterTreeReadsAndCopy(): String = js(
    """(function () {
        var reads = 0;
        function tree() {
            var e = new Error();
            e.stack = "";
            ["name", "message", "stack"].forEach(function (k) {
                Object.defineProperty(e, k, { configurable: true, get: function () { reads++; return tree(); } });
            });
            return e;
        }
        var r = window.muvissSentryOptions.beforeBreadcrumb({ message: "m", data: { arguments: [tree()] } });
        return reads + " " + JSON.stringify(r.data.arguments[0]);
    })()""",
)

@Suppress("UnusedParameter")
private fun scrubbedCopyOf(expr: String): String = js(
    """(function () {
        var arg = (0, eval)(expr);
        var r = window.muvissSentryOptions.beforeBreadcrumb({ message: "m", data: { arguments: [arg] } });
        return String(JSON.stringify(r.data.arguments[0]));
    })()""",
)

@Suppress("UnusedParameter")
private fun rawTokenSurvives(expr: String): Boolean = js(
    """(function () {
        var arg = (0, eval)(expr);
        var r = window.muvissSentryOptions.beforeBreadcrumb({ message: "m", data: { arguments: [arg] } });
        var seen = new Set();
        var raw = false;
        (function walk(o) {
            if (typeof o === "string") { if (o.indexOf("token=x") >= 0) raw = true; return; }
            if (!o || typeof o !== "object" || seen.has(o)) return;
            seen.add(o);
            Object.keys(o).forEach(function (k) { walk(o[k]); });
        })(r.data.arguments[0]);
        return raw;
    })()""",
)
