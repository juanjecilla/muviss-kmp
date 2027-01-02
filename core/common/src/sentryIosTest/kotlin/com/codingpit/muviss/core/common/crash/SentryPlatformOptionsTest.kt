package com.codingpit.muviss.core.common.crash

import cocoapods.Sentry.SentryBreadcrumb
import cocoapods.Sentry.SentryDebugMeta
import cocoapods.Sentry.SentryEvent
import cocoapods.Sentry.SentryException
import cocoapods.Sentry.SentryFrame
import cocoapods.Sentry.SentryMechanism
import cocoapods.Sentry.SentryMessage
import cocoapods.Sentry.SentryRequest
import cocoapods.Sentry.SentryStacktrace
import cocoapods.Sentry.SentryThread
import cocoapods.Sentry.SentryUser
import io.sentry.kotlin.multiplatform.SentryOptions
import io.sentry.kotlin.multiplatform.SentryPlatformOptions
import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import platform.Foundation.NSJSONSerialization
import platform.Foundation.NSString
import platform.Foundation.NSUTF8StringEncoding
import platform.Foundation.create
import platform.Foundation.dataUsingEncoding
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What [applyFrom] sets on real Cocoa options, and what its callbacks do to a real Cocoa event. */
@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
class SentryPlatformOptionsTest {

    private val gate = CrashReportGate()
    private val options = SentryPlatformOptions().apply {
        val config = CrashReportingConfig(dsn = "https://key@o1.ingest.sentry.io/1", environment = "test", release = "r", dist = "1")
        applyFrom(SentryOptions().apply { configure(config, gate) })
    }
    private val secret = "0123456789abcdef0123456789abcdef"
    private val text = "x?api_key=$secret"

    // Not the trace id the event carries on purpose.
    private val keySecret = "fedcba9876543210fedcba9876543210"

    private fun event() = SentryEvent().apply {
        setMessage(
            SentryMessage(text).apply {
                setMessage(text)
                setParams(listOf(text))
            },
        )
        setExceptions(
            listOf(
                SentryException("cause $text", "IOException"),
                SentryException("forced $text", "IllegalStateException").apply {
                    setMechanism(
                        SentryMechanism("generic").apply {
                            setDesc(text)
                            setData(mapOf("detail" to text))
                        },
                    )
                },
            ),
        )
        setBreadcrumbs(
            listOf(
                SentryBreadcrumb().apply {
                    setType("http")
                    setCategory("http")
                    setMessage("request")
                },
                SentryBreadcrumb().apply {
                    setCategory("navigation")
                    setMessage("SearchRoute")
                    setData(mapOf("detail" to text))
                },
            ),
        )
        setTags(mapOf("tag" to text))
        setContext(mapOf("nested" to mapOf("list" to listOf(text), "kept" to "harmless"), "trace" to mapOf("trace_id" to secret)))
        setExtra(mapOf("extra" to text))
        setRequest(SentryRequest().apply { setUrl("https://example.com") })
        setUser(SentryUser("id"))
    }

    @Test
    fun the_options_reach_the_platform() {
        assertEquals("https://key@o1.ingest.sentry.io/1", options.dsn())
        assertEquals("test", options.environment())
        assertEquals("r", options.releaseName())
        assertEquals("1", options.dist())
        assertFalse(options.sendDefaultPii())
        assertFalse(options.enableAutoSessionTracking())
        assertFalse(options.enableCaptureFailedRequests())
    }

    @Test
    fun an_event_is_scrubbed_in_every_text_field() {
        val sent = assertNotNull(assertNotNull(options.beforeSend()).invoke(event()))

        val fields = sent.serialize()
        assertFalse(secret in fields.filterKeys { it != "contexts" }.toString(), "not scrubbed: $fields")
        assertEquals<Any?>(listOf("IOException", "IllegalStateException"), sent.exceptions?.map { (it as SentryException).type })
        assertEquals<Any?>(listOf("SearchRoute"), sent.breadcrumbs?.map { (it as SentryBreadcrumb).message })
        assertEquals<Any?>(
            mapOf(
                "nested" to mapOf("list" to listOf("x?api_key=[redacted]"), "kept" to "harmless"),
                "trace" to mapOf("trace_id" to secret),
            ),
            sent.context?.toMap(),
        )
        assertNull(sent.request)
        assertNull(sent.user)
    }

    @Test
    fun an_event_still_encodes_to_json_with_its_value_types() {
        // Parsed, so that the values are the ones Foundation makes and not Kotlin's.
        val context = NSString.create(string = """{"app":{"flag":true,"count":3,"ratio":0.5,"device_app_hash":"0123456789abcdef0123456789abcdef01234567"},"other":{"detail":"$text"}}""")
            .dataUsingEncoding(NSUTF8StringEncoding)
            ?.let { NSJSONSerialization.JSONObjectWithData(it, 0u, null) } as Map<*, *>
        val event = event().apply {
            setContext(context.toMap())
            setServerName("marker-host")
        }

        val fields = assertNotNull(assertNotNull(options.beforeSend()).invoke(event)).serialize()

        assertFalse("marker-h" in fields.toString(), "$fields")
        assertFalse("device_app_hash" in fields.toString(), "$fields")
        assertTrue(NSJSONSerialization.isValidJSONObject(fields))
        val json = assertNotNull(NSJSONSerialization.dataWithJSONObject(fields, 0u, null)).let { NSString.create(it, NSUTF8StringEncoding) }.toString()
        listOf("\"flag\":true", "\"count\":3", "\"ratio\":0.5", "[redacted]").forEach { assertTrue(it in json, "$it is kept: $json") }
    }

    // Parsed, so that the values are Foundation's own: its booleans are what a Kotlin copy turns into numbers.
    @Suppress("UNCHECKED_CAST") // Its keys are the JSON's, all strings.
    private fun foundationMap(json: String): Map<Any?, Any?> = NSString.create(string = json)
        .dataUsingEncoding(NSUTF8StringEncoding)
        ?.let { NSJSONSerialization.JSONObjectWithData(it, 0u, null) } as Map<Any?, Any?>

    @Test
    fun a_changed_extra_dictionary_keeps_its_booleans_and_loses_a_credential_in_a_key() {
        val dictionary = """{"flag":true,"count":3,"$keySecret":"kept","detail":"$text"}"""
        val event = event().apply { setExtra(foundationMap(dictionary)) }

        val fields = assertNotNull(assertNotNull(options.beforeSend()).invoke(event)).serialize()

        assertTrue(NSJSONSerialization.isValidJSONObject(fields))
        val json = assertNotNull(NSJSONSerialization.dataWithJSONObject(fields, 0u, null)).let { NSString.create(it, NSUTF8StringEncoding) }.toString()
        assertFalse(keySecret in json, json)
        listOf("\"flag\":true", "\"count\":3", "api_key=[redacted]").forEach { assertTrue(it in json, "$it is kept: $json") }
    }

    @Test
    fun a_changed_breadcrumb_dictionary_keeps_its_booleans_and_loses_a_credential_in_a_key() {
        val crumb = SentryBreadcrumb().apply {
            setCategory("navigation")
            setData(foundationMap("""{"flag":true,"nested":{"on":true,"$keySecret":"kept"},"detail":"$text"}"""))
        }

        val sent = assertNotNull(assertNotNull(options.beforeBreadcrumb()).invoke(crumb))

        val json = assertNotNull(NSJSONSerialization.dataWithJSONObject(sent.serialize(), 0u, null)).let { NSString.create(it, NSUTF8StringEncoding) }.toString()
        assertFalse(keySecret in json, json)
        listOf("\"flag\":true", "\"on\":true", "api_key=[redacted]").forEach { assertTrue(it in json, "$it is kept: $json") }
    }

    @Test
    fun a_device_identity_is_removed_from_contexts_and_the_model_is_kept() {
        // Foundation-backed, as Cocoa's own contexts are; a Kotlin map cannot be added to NSMutableDictionary.
        @Suppress("UNCHECKED_CAST") // Its keys are the JSON's, all strings.
        val contexts = NSString.create(string = """{"device":{"id":"marker-id","name":"marker-name","boot_time":"marker-boot","model":"kept-model"},"app":{"device_app_hash":"marker-hash","version":"kept-version"}}""")
            .dataUsingEncoding(NSUTF8StringEncoding)
            ?.let { NSJSONSerialization.JSONObjectWithData(it, 0u, null) } as Map<String, Any?>

        val json = NSString.create(NSJSONSerialization.dataWithJSONObject(contextsWithoutDeviceIdentity(contexts), 0u, null)!!, NSUTF8StringEncoding).toString()

        listOf("marker-id", "marker-name", "marker-boot", "marker-hash").forEach { assertFalse(it in json, "$it is sent: $json") }
        listOf("kept-model", "kept-version").forEach { assertTrue(it in json, "$it is dropped: $json") }
    }

    @Test
    fun an_event_names_its_code_files_without_the_install_directory() {
        val path = "/private/var/containers/Bundle/Application/marker-install/Muviss.app/Muviss"
        fun stack() = SentryStacktrace(frames = listOf(SentryFrame().apply { setPackage(path) }), registers = emptyMap<Any?, Any>())
        val event = event().apply {
            setDebugMeta(listOf(SentryDebugMeta().apply { setCodeFile(path) }))
            setStacktrace(stack())
            setThreads(listOf(SentryThread(threadId = null).apply { setStacktrace(stack()) }))
        }

        val fields = assertNotNull(assertNotNull(options.beforeSend()).invoke(event)).serialize().toString()

        assertFalse("marker-install" in fields, fields)
        assertTrue("/Application/-/Muviss.app/Muviss" in fields, fields)
    }

    @Test
    fun nothing_is_sent_while_reports_are_off() {
        gate.enabled = false

        assertNull(assertNotNull(options.beforeSend()).invoke(event()))
    }

    @Test
    fun a_breadcrumb_is_scrubbed_and_a_request_one_is_dropped() {
        val before = assertNotNull(options.beforeBreadcrumb())

        assertNull(
            before(
                SentryBreadcrumb().apply {
                    setType("http")
                    setCategory("http")
                },
            ),
        )
        assertTrue("[redacted]" in assertNotNull(before(SentryBreadcrumb().apply { setMessage(text) })).message.orEmpty())
    }
}
