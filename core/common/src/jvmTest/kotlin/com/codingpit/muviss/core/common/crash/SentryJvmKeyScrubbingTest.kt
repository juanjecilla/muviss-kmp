package com.codingpit.muviss.core.common.crash

import io.sentry.Breadcrumb
import io.sentry.Hint
import io.sentry.SentryEvent
import io.sentry.SentryOptions
import io.sentry.protocol.Device
import io.sentry.protocol.Mechanism
import io.sentry.protocol.SentryException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import io.sentry.kotlin.multiplatform.SentryOptions as KmpOptions

/** Keys of the maps the Java SDK's event and breadcrumb carry are scrubbed as well as their values (#1865). */
class SentryJvmKeyScrubbingTest {

    private val secret = "0123456789abcdef0123456789abcdef"
    private val options = SentryOptions().apply {
        applyFrom(KmpOptions().apply { configure(CrashReportingConfig(dsn = "https://key@o1.ingest.sentry.io/1", environment = "test", release = "r", dist = "1"), CrashReportGate()) })
    }

    @Test
    fun an_event_leaves_without_a_credential_in_the_keys_of_its_extras_mechanism_data_or_tags() {
        val event = SentryEvent().apply {
            setExtra(secret, "kept")
            setTag("token=abc", "kept")
            exceptions = listOf(
                SentryException().apply {
                    value = "boom"
                    mechanism = Mechanism().apply { data = mutableMapOf<String, Any?>(secret to "kept") }
                },
            )
        }

        val sent = assertNotNull(assertNotNull(options.beforeSend).execute(event, Hint()))

        assertEquals(mapOf<String, Any?>("[redacted]" to "kept"), sent.extras)
        assertEquals(mapOf<String, Any?>("[redacted]" to "kept"), sent.exceptions!!.single().mechanism!!.data)
        assertEquals(mapOf("token=[redacted]" to "kept"), sent.tags)
    }

    @Test
    fun a_breadcrumb_leaves_without_a_credential_in_the_keys_of_its_data() {
        val crumb = Breadcrumb().apply {
            message = "m"
            setData(secret, "kept")
            setData("flag", true)
        }

        val sent = assertNotNull(assertNotNull(options.beforeBreadcrumb).execute(crumb, Hint()))

        assertFalse(secret in sent.data.keys, "${sent.data}")
        assertEquals(mapOf<String, Any?>("[redacted]" to "kept", "flag" to true), sent.data)
        assertTrue(sent.data.size == 2)
    }

    @Test
    fun tags_whose_keys_scrub_to_one_name_both_survive() {
        val event = SentryEvent().apply {
            setTag("token=a", "first")
            setTag("token=b", "second")
        }

        val sent = assertNotNull(assertNotNull(options.beforeSend).execute(event, Hint()))

        assertEquals(mapOf("token=[redacted]" to "first", "token=[redacted] #2" to "second"), sent.tags)
    }

    @Test
    fun a_renamed_context_leaves_under_neither_its_original_name_nor_its_unsanitized_value() {
        val event = SentryEvent().apply {
            contexts.setDevice(Device().apply { model = "Pixel" })
            contexts.set("token=abc", mapOf("detail" to "token=def"))
        }

        val sent = assertNotNull(assertNotNull(options.beforeSend).execute(event, Hint()))

        assertNull(sent.contexts.get("token=abc"))
        assertFalse(sent.contexts.entrySet().any { (_, value) -> value.toString().contains("token=def") }, "${sent.contexts.entrySet()}")
        assertEquals(mapOf<String, Any?>("detail" to "token=[redacted]"), sent.contexts.get("token=[redacted]"))
        // Not renamed, so kept; the identity cleanup still applies to it.
        assertEquals("Pixel", sent.contexts.device?.model)
    }
}
