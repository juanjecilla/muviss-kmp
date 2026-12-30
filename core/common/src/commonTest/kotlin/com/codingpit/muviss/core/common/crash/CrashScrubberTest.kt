package com.codingpit.muviss.core.common.crash

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

class CrashScrubberTest {

    private val tmdbKey = "0123456789abcdef0123456789abcdef"

    @Test
    fun an_api_key_in_a_url_in_a_message_is_removed() {
        val message = "Request failed: GET https://api.themoviedb.org/3/search/multi?query=alien&api_key=$tmdbKey&language=en-US"

        val scrubbed = CrashScrubber.scrub(message)

        assertFalse(scrubbed.contains(tmdbKey), scrubbed)
        // The rest of the diagnosis survives: which call, which parameters.
        assertEquals(
            "Request failed: GET https://api.themoviedb.org/3/search/multi?query=alien&api_key=[redacted]&language=en-US",
            scrubbed,
        )
    }

    @Test
    fun a_key_at_the_end_of_the_url_is_removed() {
        assertEquals("https://x.test/a?api_key=[redacted]", CrashScrubber.scrub("https://x.test/a?api_key=$tmdbKey"))
    }

    @Test
    fun the_spellings_of_a_key_are_all_covered() {
        listOf("api_key", "apikey", "API-KEY", "access_token", "refresh_token", "id_token", "client_secret", "code_verifier", "password")
            .forEach { name ->
                val scrubbed = CrashScrubber.scrub("bad request ?$name=s3cr3t-value&x=1")
                assertFalse(scrubbed.contains("s3cr3t-value"), "$name: $scrubbed")
                assertEquals("bad request ?$name=[redacted]&x=1", scrubbed)
            }
    }

    @Test
    fun a_header_or_json_style_secret_is_removed() {
        assertEquals("apikey: [redacted]", CrashScrubber.scrub("apikey: eyJhbGciOi.payload.sig"))
        assertEquals("""{"access_token":"[redacted]"}""", CrashScrubber.scrub("""{"access_token":"abc123"}"""))
    }

    @Test
    fun a_bearer_credential_is_removed() {
        val scrubbed = CrashScrubber.scrub("401 for Authorization: Bearer eyJhbGciOi.payload.sig-_=")

        assertFalse(scrubbed.contains("eyJhbGciOi"), scrubbed)
        assertEquals("401 for Authorization: Bearer [redacted]", scrubbed)
    }

    @Test
    fun an_own_tmdb_key_is_removed_by_shape_even_with_no_name_in_front_of_it() {
        // EPIC 46: the user types it, so it can appear anywhere.
        val v4 = "eyJhbGciOiJIUzI1NiJ9.eyJhdWQiOiJhYmMifQ.c2lnbmF0dXJl"
        val scrubbed = CrashScrubber.scrub("rejected [$tmdbKey] and also $v4 for the user")

        assertFalse(scrubbed.contains(tmdbKey), scrubbed)
        assertFalse(scrubbed.contains("eyJhbGci"), scrubbed)
        assertEquals("rejected [[redacted]] and also [redacted] for the user", scrubbed)
    }

    @Test
    fun a_shorter_or_longer_hex_run_is_not_mistaken_for_a_key() {
        val sha1 = "da39a3ee5e6b4b0d3255bfef95601890afd80709"
        assertEquals("commit $sha1", CrashScrubber.scrub("commit $sha1"))
        assertEquals("id abc123", CrashScrubber.scrub("id abc123"))
    }

    @Test
    fun text_with_nothing_secret_in_it_is_returned_unchanged() {
        val message = "Unable to resolve host api.themoviedb.org: no address associated with hostname"

        assertEquals(message, CrashScrubber.scrub(message))
    }

    @Test
    fun null_stays_null() {
        assertEquals(null, CrashScrubber.scrubOrNull(null))
    }

    @Test
    fun text_inside_maps_and_lists_is_scrubbed_and_other_values_are_kept() {
        val value = mapOf("a" to listOf("token=x", 3), "b" to mapOf("c" to "token=y", "d" to null))

        assertEquals(mapOf("a" to listOf("token=[redacted]", 3), "b" to mapOf("c" to "token=[redacted]", "d" to null)), CrashScrubber.scrubValue(value))
    }

    @Test
    fun a_key_that_looks_like_a_credential_is_scrubbed_at_any_depth() {
        val key = "0123456789abcdef0123456789abcdef"
        val value = mapOf(key to "kept", "outer" to listOf(mapOf("token=abc" to 1)))

        assertEquals(mapOf("[redacted]" to "kept", "outer" to listOf(mapOf("token=[redacted]" to 1))), CrashScrubber.scrubValue(value))
    }

    @Test
    fun a_map_with_nothing_to_scrub_is_returned_itself() {
        val value = mapOf("flag" to true, "nested" to listOf(mapOf("n" to 1)))

        assertTrue(CrashScrubber.scrubValue(value) === value)
    }

    @Test
    fun a_map_that_contains_itself_is_scrubbed_without_overflowing_the_stack() {
        val self = mutableMapOf<String, Any?>("t" to "token=x")
        self["self"] = self

        assertEquals(mapOf("t" to "token=[redacted]", "self" to CrashScrubber.CIRCULAR), CrashScrubber.scrubValue(self))
    }

    @Test
    fun a_list_that_contains_itself_is_scrubbed_without_overflowing_the_stack() {
        val self = mutableListOf<Any?>("token=x")
        self.add(self)

        assertEquals(listOf("token=[redacted]", CrashScrubber.CIRCULAR), CrashScrubber.scrubValue(self))
    }

    @Test
    fun a_container_reached_twice_is_not_a_cycle() {
        val shared = mapOf("t" to "token=x")

        assertEquals(listOf(mapOf("t" to "token=[redacted]"), mapOf("t" to "token=[redacted]")), CrashScrubber.scrubValue(listOf(shared, shared)))
    }

    @Test
    fun a_chain_deeper_than_the_cap_is_truncated() {
        var chain: Any? = "token=x"
        repeat(200) { chain = listOf(chain) }

        assertTrue(CrashScrubber.scrubValue(chain).toString().contains(CrashScrubber.TRUNCATED))
    }

    @Test
    fun the_trace_context_is_kept() {
        val ids = mapOf("trace_id" to "0123456789abcdef0123456789abcdef")

        assertEquals(mapOf("trace" to ids, "other" to mapOf("trace_id" to "[redacted]")), CrashScrubber.scrubContexts(mapOf("trace" to ids, "other" to ids)))
    }

    @Test
    fun an_install_path_keeps_only_what_every_device_shares() {
        mapOf(
            "/private/var/containers/Bundle/Application/0A1B-2C3D/Muviss.app/Frameworks/Shared.framework/Shared" to
                "/private/var/containers/Bundle/Application/-/Muviss.app/Frameworks/Shared.framework/Shared",
            "/data/app/~~aB3_x==/com.codingpit.muviss-Qz9-k==/lib/arm64/lib.so" to "/data/app/com.codingpit.muviss/lib/arm64/lib.so",
            "/data/app/com.codingpit.muviss-1/base.apk" to "/data/app/com.codingpit.muviss/base.apk",
            "/system/lib64/libc.so" to "/system/lib64/libc.so",
        ).forEach { (path, sent) -> assertEquals(sent, CrashScrubber.scrubInstallPath(path)) }
    }

    @Test
    fun colliding_scrubbed_keys_keep_every_entry_with_a_suffix_on_the_later_one() {
        val value = linkedMapOf<String, Any>("token=a" to 1, "token=b" to 2, "token=c" to 3)

        assertEquals(
            linkedMapOf<String, Any>("token=[redacted]" to 1, "token=[redacted] #2" to 2, "token=[redacted] #3" to 3),
            CrashScrubber.scrubValue(value),
        )
    }

    @Test
    fun an_unchanged_key_colliding_with_a_scrubbed_one_is_the_one_suffixed() {
        val value = linkedMapOf<String, Any>("token=a" to 1, "token=[redacted]" to 2)

        assertEquals(linkedMapOf<String, Any>("token=[redacted]" to 1, "token=[redacted] #2" to 2), CrashScrubber.scrubValue(value))
    }

    @Test
    fun context_names_are_scrubbed_and_colliding_names_keep_both() {
        val contexts = linkedMapOf<String, Any>("token=abc" to mapOf("k" to 1), "token=def" to mapOf("k" to 2))

        assertEquals(
            linkedMapOf<String, Any>("token=[redacted]" to mapOf("k" to 1), "token=[redacted] #2" to mapOf("k" to 2)),
            CrashScrubber.scrubContexts(contexts),
        )
    }

    @Test
    fun colliding_tag_keys_keep_both_values_under_distinct_scrubbed_keys() {
        val tags = linkedMapOf("token=a" to "first", "token=b" to "second")

        assertEquals(linkedMapOf("token=[redacted]" to "first", "token=[redacted] #2" to "second"), CrashScrubber.scrubTags(tags))
    }

    @Test
    fun a_natural_suffix_is_never_handed_out_twice() {
        val value = linkedMapOf<String, Any>("token=a" to 1, "token=[redacted] #2" to 2, "token=b" to 3)

        assertEquals(
            linkedMapOf<String, Any>("token=[redacted]" to 1, "token=[redacted] #2" to 2, "token=[redacted] #3" to 3),
            CrashScrubber.scrubValue(value),
        )
    }

    @Test
    fun eight_thousand_colliding_keys_are_scrubbed_in_linear_time_and_none_is_lost() {
        val value = LinkedHashMap<String, Any>()
        for (i in 0 until 8_000) value["token=$i"] = i

        val started = TimeSource.Monotonic.markNow()
        val scrubbed = CrashScrubber.scrubValue(value) as Map<*, *>
        val elapsed = started.elapsedNow()

        assertEquals(8_000, scrubbed.size)
        assertEquals(7_999, scrubbed["token=[redacted] #8000"])
        // A quadratic search takes tens of seconds on this input; the bound only has to be far above a linear pass.
        assertTrue(elapsed < 10.seconds, "took $elapsed")
    }
}
