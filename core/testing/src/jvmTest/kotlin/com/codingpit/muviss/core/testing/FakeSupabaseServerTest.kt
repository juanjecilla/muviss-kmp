package com.codingpit.muviss.core.testing

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.patch
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * The fixture is only worth having if it is faithful, so each behaviour the
 * sync tests lean on is pinned here directly, over raw HTTP and with no sync
 * code involved. When one of these changes, `supabase/migrations` and
 * `supabase/tests` are what it has to agree with.
 */
class FakeSupabaseServerTest {

    private var serverNow = 1_000_000L
    private val server = FakeSupabaseServer(serverClock = { serverNow })
    private val client = HttpClient(server.engine)
    private val token = server.signUp("alice")

    private fun entry(mediaId: String, updatedAt: Long, vararg extra: Pair<String, Any?>): JsonObject = JsonObject(
        buildMap {
            put("media_id", JsonPrimitive(mediaId))
            put("media_type", JsonPrimitive("MOVIE"))
            put("title", JsonPrimitive("Title $mediaId"))
            put("production_status", JsonPrimitive("RELEASED"))
            put("added_at_epoch_ms", JsonPrimitive(1L))
            put("updated_at_epoch_ms", JsonPrimitive(updatedAt))
            extra.forEach { (k, v) ->
                put(
                    k,
                    when (v) {
                        null -> JsonNull
                        is Number -> JsonPrimitive(v)
                        is Boolean -> JsonPrimitive(v)
                        else -> JsonPrimitive(v.toString())
                    },
                )
            }
        },
    )

    private suspend fun upsert(table: String, rows: List<JsonObject>, bearer: String = token, merge: Boolean = true): HttpResponse = client.post("http://fake/rest/v1/$table") {
        header("apikey", "anon")
        header("Authorization", "Bearer $bearer")
        if (merge) header("Prefer", "resolution=merge-duplicates,return=minimal")
        setBody(io.ktor.http.content.TextContent(JsonArray(rows).toString(), io.ktor.http.ContentType.Application.Json))
    }

    private suspend fun select(table: String, query: String = "", bearer: String = token): List<JsonObject> {
        val response = client.get("http://fake/rest/v1/$table?select=*$query") {
            header("apikey", "anon")
            header("Authorization", "Bearer $bearer")
        }
        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
        return (Json.parseToJsonElement(response.bodyAsText()) as JsonArray).map { it as JsonObject }
    }

    private fun JsonObject.seq(): Long = getValue("server_seq").jsonPrimitive.long

    @Test
    fun a_column_absent_from_every_object_in_the_body_is_left_as_stored() = runTest {
        upsert("collection_entry", listOf(entry("m1", 10, "rating" to 8)))

        // The client cleared the rating locally and sent no "rating" key at all.
        upsert("collection_entry", listOf(entry("m1", 20)))

        assertEquals(8L, server.row("collection_entry", "alice", "m1")!!.getValue("rating").jsonPrimitive.long)
    }

    @Test
    fun an_explicit_null_clears_the_column() = runTest {
        upsert("collection_entry", listOf(entry("m1", 10, "rating" to 8)))

        upsert("collection_entry", listOf(entry("m1", 20, "rating" to null)))

        assertEquals(JsonNull, server.row("collection_entry", "alice", "m1")!!.getValue("rating"))
    }

    @Test
    fun a_key_present_in_one_object_is_null_for_the_objects_that_lack_it() = runTest {
        upsert("collection_entry", listOf(entry("a", 10, "note" to "keep me"), entry("b", 10, "note" to "and me")))

        // "note" is in the union (object a carries it), so object b's missing key becomes NULL.
        upsert("collection_entry", listOf(entry("a", 20, "note" to "changed"), entry("b", 20)))

        assertEquals("changed", server.row("collection_entry", "alice", "a")!!.getValue("note").jsonPrimitive.content)
        assertEquals(JsonNull, server.row("collection_entry", "alice", "b")!!.getValue("note"))
    }

    @Test
    fun a_strictly_older_write_is_discarded_with_a_2xx_and_keeps_its_server_seq() = runTest {
        upsert("collection_entry", listOf(entry("m1", 50, "title" to "current")))
        val seqBefore = server.row("collection_entry", "alice", "m1")!!.seq()

        val response = upsert("collection_entry", listOf(entry("m1", 40, "title" to "stale")))

        assertTrue(response.status.value in 200..299)
        val stored = server.row("collection_entry", "alice", "m1")!!
        assertEquals("current", stored.getValue("title").jsonPrimitive.content)
        assertEquals(seqBefore, stored.seq(), "a discarded write must not move the row in the change feed")
    }

    private fun play(updatedAt: Long, rewatch: Boolean, deleted: Boolean = false, merged: Boolean = false): JsonObject = JsonObject(
        mapOf(
            "id" to JsonPrimitive("e2@1000"),
            "episode_id" to JsonPrimitive("e2"),
            "media_id" to JsonPrimitive("m1"),
            "watched_at_epoch_ms" to JsonPrimitive(1_000L),
            "updated_at_epoch_ms" to JsonPrimitive(updatedAt),
            "deleted" to JsonPrimitive(deleted),
            "rewatch" to JsonPrimitive(rewatch),
            "merged" to JsonPrimitive(merged),
        ),
    )

    private fun storedPlay(): JsonObject = server.row("episode_play", "alice", "e2@1000")!!

    private fun JsonObject.flag(name: String): Boolean = getValue(name).jsonPrimitive.content.toBoolean()

    @Test
    fun a_merge_tombstone_on_a_marked_play_leaves_it_live() = runTest {
        upsert("episode_play", listOf(play(updatedAt = 1_000, rewatch = true)))

        upsert("episode_play", listOf(play(updatedAt = 2_000, rewatch = false, deleted = true, merged = true)))

        assertEquals(false, storedPlay().flag("deleted"))
        assertEquals(false, storedPlay().flag("merged"))
    }

    @Test
    fun a_stale_marked_write_brings_back_a_play_the_merge_removed() = runTest {
        upsert("episode_play", listOf(play(updatedAt = 5_000, rewatch = false, deleted = true, merged = true)))
        val seqBefore = storedPlay().seq()

        upsert("episode_play", listOf(play(updatedAt = 1_000, rewatch = true)))

        assertEquals(false, storedPlay().flag("deleted"))
        assertEquals(true, storedPlay().flag("rewatch"))
        assertTrue(storedPlay().seq() > seqBefore)
    }

    @Test
    fun a_stale_marked_removal_by_the_person_stays_a_final_removal() = runTest {
        upsert("episode_play", listOf(play(updatedAt = 5_000, rewatch = false, deleted = true, merged = true)))

        upsert("episode_play", listOf(play(updatedAt = 1_000, rewatch = true, deleted = true)))

        assertEquals(true, storedPlay().flag("deleted"))
        assertEquals(false, storedPlay().flag("merged"))
    }

    @Test
    fun a_stale_removal_by_the_person_outranks_the_merge() = listOf(false, true).forEach { mergeTombstone ->
        runTest {
            val fresh = FakeSupabaseServer(serverClock = { serverNow })
            val freshClient = HttpClient(fresh.engine)
            val bearer = fresh.signUp("alice")
            suspend fun send(row: JsonObject) = freshClient.post("http://fake/rest/v1/episode_play") {
                header("apikey", "anon")
                header("Authorization", "Bearer $bearer")
                header("Prefer", "resolution=merge-duplicates,return=minimal")
                setBody(io.ktor.http.content.TextContent(JsonArray(listOf(row)).toString(), io.ktor.http.ContentType.Application.Json))
            }
            send(play(updatedAt = 5_000, rewatch = false, deleted = mergeTombstone, merged = true))
            val seqBefore = fresh.row("episode_play", "alice", "e2@1000")!!.seq()

            send(play(updatedAt = 4_000, rewatch = false, deleted = true))

            val stored = fresh.row("episode_play", "alice", "e2@1000")!!
            assertEquals(true, stored.flag("deleted"), "over a merge tombstone: $mergeTombstone")
            assertEquals(false, stored.flag("merged"))
            assertEquals(5_000L, stored.getValue("updated_at_epoch_ms").jsonPrimitive.long)
            assertTrue(stored.seq() > seqBefore)
        }
    }

    @Test
    fun a_marked_merge_tombstone_upserted_over_a_removal_by_the_person_keeps_the_removal() = runTest {
        upsert("episode_play", listOf(play(updatedAt = 2_000, rewatch = false, deleted = true)))

        upsert("episode_play", listOf(play(updatedAt = 5_000, rewatch = true, deleted = true, merged = true)))

        assertEquals(true, storedPlay().flag("deleted"))
        assertEquals(true, storedPlay().flag("rewatch"))
    }

    @Test
    fun a_removal_from_a_clock_ahead_keeps_its_removal_time_when_the_stamp_is_clamped() = runTest {
        // #1709 r6: the device's clock is 15 minutes ahead; it removed a viewing it had recorded 1 minute before.
        val watchedAt = serverNow + 14 * MINUTE
        val removedAt = serverNow + 15 * MINUTE
        upsert("episode_play", listOf(removal("e2@$watchedAt", watchedAt = watchedAt, removedAt = removedAt)))

        val stored = server.row("episode_play", "alice", "e2@$watchedAt")!!
        assertEquals(serverNow + 60_000L, stored.getValue("updated_at_epoch_ms").jsonPrimitive.long, "the stamp is clamped")
        assertEquals(removedAt, stored.getValue("removed_at_epoch_ms").jsonPrimitive.long, "the cutoff every device compares with is not")
    }

    @Test
    fun a_removal_time_is_bounded_by_the_ceiling_or_the_merge_window_past_the_viewing() = runTest {
        upsert("episode_play", listOf(removal("e2@1000", watchedAt = 1_000L, removedAt = serverNow + DAY)))
        upsert("episode_play", listOf(removal("e2@${serverNow + DAY}", watchedAt = serverNow + DAY, removedAt = serverNow + 2 * DAY)))

        assertEquals(serverNow + 60_000L, storedPlay().getValue("removed_at_epoch_ms").jsonPrimitive.long)
        val ahead = server.row("episode_play", "alice", "e2@${serverNow + DAY}")!!
        assertEquals(serverNow + DAY + 5 * MINUTE, ahead.getValue("removed_at_epoch_ms").jsonPrimitive.long)
    }

    @Test
    fun a_removal_with_no_removal_time_keeps_its_unclamped_stamp_as_one() = runTest {
        // #1709 r8: a removal written before the column (restored from a backup) reaches the server with none.
        val watchedAt = serverNow + 14 * MINUTE
        val removedAt = serverNow + 15 * MINUTE
        upsert("episode_play", listOf(JsonObject(removal("e2@$watchedAt", watchedAt = watchedAt, removedAt = removedAt) + ("removed_at_epoch_ms" to JsonNull))))
        upsert("episode_play", listOf(play(updatedAt = 2_000, rewatch = false, deleted = true, merged = true)))

        val stored = server.row("episode_play", "alice", "e2@$watchedAt")!!
        assertEquals(serverNow + 60_000L, stored.getValue("updated_at_epoch_ms").jsonPrimitive.long, "the stamp is clamped")
        assertEquals(removedAt, stored.getValue("removed_at_epoch_ms").jsonPrimitive.long, "the removal time is the stamp it was sent with")
        assertEquals(JsonNull, storedPlay()["removed_at_epoch_ms"] ?: JsonNull, "a merge tombstone takes none")
    }

    private fun removal(id: String, watchedAt: Long, removedAt: Long): JsonObject = JsonObject(
        mapOf(
            "id" to JsonPrimitive(id),
            "episode_id" to JsonPrimitive("e2"),
            "media_id" to JsonPrimitive("m1"),
            "watched_at_epoch_ms" to JsonPrimitive(watchedAt),
            "updated_at_epoch_ms" to JsonPrimitive(removedAt),
            "deleted" to JsonPrimitive(true),
            "rewatch" to JsonPrimitive(false),
            "merged" to JsonPrimitive(false),
            "removed_at_epoch_ms" to JsonPrimitive(removedAt),
        ),
    )

    @Test
    fun the_merge_cannot_undo_a_removal_by_the_person() = runTest {
        upsert("episode_play", listOf(play(updatedAt = 2_000, rewatch = false, deleted = true)))
        val seqBefore = storedPlay().seq()

        upsert("episode_play", listOf(play(updatedAt = 3_000, rewatch = false, merged = true)))

        assertEquals(true, storedPlay().flag("deleted"))
        assertEquals(2_000L, storedPlay().getValue("updated_at_epoch_ms").jsonPrimitive.long)
        assertTrue(storedPlay().seq() > seqBefore, "the device that tried pulls the removal back")

        upsert("episode_play", listOf(play(updatedAt = 4_000, rewatch = false, deleted = true, merged = true)))
        assertEquals(false, storedPlay().flag("merged"))
    }

    @Test
    fun a_stale_play_write_still_sets_the_rewatch_mark_and_is_pulled_again() = runTest {
        upsert("episode_play", listOf(play(updatedAt = 5_000, rewatch = false)))
        val seqBefore = server.row("episode_play", "alice", "e2@1000")!!.seq()

        upsert("episode_play", listOf(play(updatedAt = 4_000, rewatch = true, deleted = true)))

        val stored = server.row("episode_play", "alice", "e2@1000")!!
        assertEquals(true, stored.getValue("rewatch").jsonPrimitive.content.toBoolean())
        assertEquals(false, stored.getValue("deleted").jsonPrimitive.content.toBoolean(), "the rest of the stale write is discarded")
        assertEquals(5_000L, stored.getValue("updated_at_epoch_ms").jsonPrimitive.long)
        assertTrue(stored.seq() > seqBefore)
    }

    @Test
    fun a_stale_play_write_that_adds_no_mark_keeps_its_server_seq() = runTest {
        upsert("episode_play", listOf(play(updatedAt = 5_000, rewatch = true)))
        val seqBefore = server.row("episode_play", "alice", "e2@1000")!!.seq()

        upsert("episode_play", listOf(play(updatedAt = 4_000, rewatch = true)))

        assertEquals(seqBefore, server.row("episode_play", "alice", "e2@1000")!!.seq())
    }

    @Test
    fun a_play_write_without_the_mark_does_not_clear_it() = runTest {
        upsert("episode_play", listOf(play(updatedAt = 5_000, rewatch = true)))

        upsert("episode_play", listOf(play(updatedAt = 6_000, rewatch = false, deleted = true)))

        val stored = server.row("episode_play", "alice", "e2@1000")!!
        assertEquals(true, stored.getValue("rewatch").jsonPrimitive.content.toBoolean())
        assertEquals(true, stored.getValue("deleted").jsonPrimitive.content.toBoolean())
    }

    @Test
    fun an_equal_timestamp_write_is_accepted_and_takes_a_new_seq() = runTest {
        upsert("collection_entry", listOf(entry("m1", 50, "title" to "first")))
        val seqBefore = server.row("collection_entry", "alice", "m1")!!.seq()

        upsert("collection_entry", listOf(entry("m1", 50, "title" to "second")))

        val stored = server.row("collection_entry", "alice", "m1")!!
        assertEquals("second", stored.getValue("title").jsonPrimitive.content)
        assertTrue(stored.seq() > seqBefore)
    }

    @Test
    fun a_timestamp_ahead_of_the_server_clock_is_clamped_to_now_plus_the_slack() = runTest {
        upsert("collection_entry", listOf(entry("m1", serverNow + 86_400_000L)))

        assertEquals(serverNow + 60_000L, server.row("collection_entry", "alice", "m1")!!.getValue("updated_at_epoch_ms").jsonPrimitive.long)
    }

    @Test
    fun a_clamped_row_can_be_overwritten_once_the_server_clock_passes_it() = runTest {
        upsert("collection_entry", listOf(entry("m1", serverNow + 86_400_000L, "title" to "from a fast clock")))

        serverNow += 120_000L
        upsert("collection_entry", listOf(entry("m1", serverNow, "title" to "an honest edit")))

        assertEquals("an honest edit", server.row("collection_entry", "alice", "m1")!!.getValue("title").jsonPrimitive.content)
    }

    @Test
    fun server_seq_comes_from_one_sequence_shared_by_every_table() = runTest {
        upsert("collection_entry", listOf(entry("m1", 10)))
        upsert(
            "episode_progress",
            listOf(JsonObject(mapOf("episode_id" to JsonPrimitive("e1"), "media_id" to JsonPrimitive("m1"), "season_number" to JsonPrimitive(1), "episode_number" to JsonPrimitive(1), "updated_at_epoch_ms" to JsonPrimitive(10)))),
        )

        val first = server.row("collection_entry", "alice", "m1")!!.seq()
        val second = server.row("episode_progress", "alice", "e1")!!.seq()

        assertTrue(second > first)
    }

    @Test
    fun an_upsert_onto_an_existing_row_leaves_a_gap_in_the_sequence() = runTest {
        upsert("collection_entry", listOf(entry("m1", 10)))
        val first = server.row("collection_entry", "alice", "m1")!!.seq()
        upsert("collection_entry", listOf(entry("m1", 20)))
        upsert("collection_entry", listOf(entry("m2", 20)))

        // The conflicting upsert drew a value in the insert trigger and another in the update trigger.
        assertEquals(first + 3, server.row("collection_entry", "alice", "m2")!!.seq())
    }

    @Test
    fun a_response_is_cut_at_max_rows_even_when_the_limit_asks_for_more() = runTest {
        server.maxRows = 3
        upsert("collection_entry", (1..10).map { entry("m$it", it.toLong()) })

        assertEquals(3, select("collection_entry").size)
        assertEquals(3, select("collection_entry", "&limit=500&order=server_seq.asc").size)
        assertEquals(2, select("collection_entry", "&limit=2").size)
    }

    @Test
    fun order_and_gt_filters_page_through_a_table_by_server_seq() = runTest {
        server.maxRows = 4
        upsert("collection_entry", (1..10).map { entry("m$it", it.toLong()) })

        val seen = mutableListOf<String>()
        var after = 0L
        while (true) {
            val page = select("collection_entry", "&order=server_seq.asc&limit=500&server_seq=gt.$after")
            if (page.isEmpty()) break
            seen += page.map { it.getValue("media_id").jsonPrimitive.content }
            after = page.last().seq()
        }

        assertEquals((1..10).map { "m$it" }.sorted(), seen.sorted())
        assertEquals(10, seen.size)
    }

    @Test
    fun without_an_order_the_result_is_in_key_order_not_change_order() = runTest {
        upsert("collection_entry", listOf(entry("b", 10), entry("a", 10)))
        upsert("collection_entry", listOf(entry("b", 20)))

        assertEquals(listOf("a", "b"), select("collection_entry").map { it.getValue("media_id").jsonPrimitive.content })
        assertEquals(listOf("a", "b"), select("collection_entry", "&order=server_seq.asc").map { it.getValue("media_id").jsonPrimitive.content })
    }

    @Test
    fun a_user_only_sees_and_overwrites_their_own_rows() = runTest {
        val bob = server.signUp("bob")
        upsert("collection_entry", listOf(entry("m1", 10, "title" to "alice's")))
        upsert("collection_entry", listOf(entry("m1", 10, "title" to "bob's")), bearer = bob)

        assertEquals(listOf("bob's"), select("collection_entry", bearer = bob).map { it.getValue("title").jsonPrimitive.content })
        assertEquals(listOf("alice's"), select("collection_entry").map { it.getValue("title").jsonPrimitive.content })
    }

    @Test
    fun an_unknown_or_expired_token_is_a_401() = runTest {
        server.expireAccessToken(token)

        val response = client.get("http://fake/rest/v1/collection_entry?select=*") {
            header("apikey", "anon")
            header("Authorization", "Bearer $token")
        }

        assertEquals(HttpStatusCode.Unauthorized, response.status)
    }

    @Test
    fun an_unknown_column_and_a_null_in_a_not_null_column_are_rejected_with_400() = runTest {
        assertEquals(HttpStatusCode.BadRequest, upsert("collection_entry", listOf(entry("m1", 10, "nonexistent" to 1))).status)
        assertEquals(HttpStatusCode.BadRequest, upsert("collection_entry", listOf(entry("m1", 10, "title" to null))).status)
        assertEquals(0, server.rows("collection_entry", "alice").size, "a rejected request writes nothing")
    }

    @Test
    fun an_upsert_of_the_same_key_twice_in_one_body_is_rejected() = runTest {
        val response = upsert("collection_entry", listOf(entry("m1", 10), entry("m1", 20)))

        assertEquals(HttpStatusCode.BadRequest, response.status)
    }

    @Test
    fun a_plain_insert_onto_an_existing_key_is_a_conflict() = runTest {
        upsert("collection_entry", listOf(entry("m1", 10)))

        assertEquals(HttpStatusCode.Conflict, upsert("collection_entry", listOf(entry("m1", 20)), merge = false).status)
    }

    private suspend fun patch(table: String, filter: String, row: JsonObject, bearer: String = token): HttpResponse = client.patch("http://fake/rest/v1/$table?$filter") {
        header("apikey", "anon")
        header("Authorization", "Bearer $bearer")
        header("Prefer", "return=representation")
        setBody(io.ktor.http.content.TextContent(row.toString(), io.ktor.http.ContentType.Application.Json))
    }

    @Test
    fun a_patch_filtered_on_the_current_server_seq_updates_the_row_and_moves_its_seq() = runTest {
        upsert("collection_entry", listOf(entry("m1", 10)))
        val seq = select("collection_entry").single().seq()

        val response = patch("collection_entry", "server_seq=eq.$seq", entry("m1", 20, "title" to "Patched"))

        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals(1, (Json.parseToJsonElement(response.bodyAsText()) as JsonArray).size)
        val stored = select("collection_entry").single()
        assertEquals("Patched", stored.getValue("title").jsonPrimitive.content)
        assertTrue(stored.seq() > seq)
    }

    @Test
    fun a_patch_with_empty_genre_ids_keeps_the_stored_ones_as_the_migration_trigger_does() = runTest {
        upsert("collection_entry", listOf(entry("m1", 10, "genre_ids" to "28")))
        val seq = select("collection_entry").single().seq()

        val response = patch("collection_entry", "server_seq=eq.$seq", entry("m1", 20, "title" to "Patched", "genre_ids" to ""))

        // The PATCH must land (not be rejected, nor answered with an empty `200 []`) and return the updated row ...
        assertEquals(HttpStatusCode.OK, response.status)
        val returned = (Json.parseToJsonElement(response.bodyAsText()) as JsonArray).single().jsonObject
        assertEquals(20L, returned.getValue("updated_at_epoch_ms").jsonPrimitive.long)
        assertTrue(returned.seq() > seq)
        // ... and the stored row moved, while the trigger keeps the stored genre_ids for an empty incoming value.
        val stored = select("collection_entry").single()
        assertEquals("Patched", stored.getValue("title").jsonPrimitive.content)
        assertEquals(20L, stored.getValue("updated_at_epoch_ms").jsonPrimitive.long)
        assertEquals("28", stored.getValue("genre_ids").jsonPrimitive.content)
    }

    @Test
    fun a_patch_the_trigger_discards_as_stale_returns_the_stored_row_with_its_old_seq() = runTest {
        upsert("collection_entry", listOf(entry("m1", 1_000_000)))
        val seq = select("collection_entry").single().seq()
        // The server clock now reads earlier: the incoming stamp is clamped below the stored one and discarded.
        serverNow = 800_000L

        val response = patch("collection_entry", "server_seq=eq.$seq", entry("m1", 1_100_000, "title" to "Patched"))

        assertEquals(HttpStatusCode.OK, response.status)
        val returned = (Json.parseToJsonElement(response.bodyAsText()) as JsonArray).single() as JsonObject
        assertEquals(seq, returned.seq(), "a discarded write keeps the sequence it had")
        assertEquals("Title m1", returned.getValue("title").jsonPrimitive.content)
    }

    @Test
    fun a_table_the_project_lacks_is_a_404_pgrst205_for_reads_and_writes() = runTest {
        server.missingTables = setOf("collection_entry")

        val read = client.get("http://fake/rest/v1/collection_entry?select=*") {
            header("apikey", "anon")
            header("Authorization", "Bearer $token")
        }
        val write = upsert("collection_entry", listOf(entry("m1", 10)))

        for (response in listOf(read, write)) {
            assertEquals(HttpStatusCode.NotFound, response.status)
            assertTrue("PGRST205" in response.bodyAsText())
        }
    }

    @Test
    fun a_patch_filtered_on_a_stale_server_seq_matches_nothing_and_changes_nothing() = runTest {
        upsert("collection_entry", listOf(entry("m1", 10)))
        val seq = select("collection_entry").single().seq()
        upsert("collection_entry", listOf(entry("m1", 15)))

        val response = patch("collection_entry", "server_seq=eq.$seq", entry("m1", 20, "title" to "Patched"))

        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals("[]", response.bodyAsText())
        assertEquals("Title m1", select("collection_entry").single().getValue("title").jsonPrimitive.content)
    }

    @Test
    fun injected_failures_answer_with_their_status_and_run_out() = runTest {
        server.failWith(503, times = 1)

        assertEquals(HttpStatusCode.ServiceUnavailable, upsert("collection_entry", listOf(entry("m1", 10))).status)
        assertEquals(HttpStatusCode.NoContent, upsert("collection_entry", listOf(entry("m1", 10))).status)
    }

    @Test
    fun a_dropped_connection_is_an_exception_not_a_response() = runTest {
        server.dropConnection(times = 1)

        assertFailsWith<java.io.IOException> { upsert("collection_entry", listOf(entry("m1", 10))) }
    }

    @Test
    fun refreshing_rotates_both_tokens_and_a_used_refresh_token_is_dead() = runTest {
        val body = """{"refresh_token":"refresh-alice"}"""
        suspend fun redeem() = client.post("http://fake/auth/v1/token?grant_type=refresh_token") {
            header("apikey", "anon")
            setBody(io.ktor.http.content.TextContent(body, io.ktor.http.ContentType.Application.Json))
        }

        val first = redeem()
        assertEquals(HttpStatusCode.OK, first.status)
        val rotated = Json.parseToJsonElement(first.bodyAsText()) as JsonObject
        assertNotEquals(token, rotated.getValue("access_token").jsonPrimitive.contentOrNull)

        assertEquals(HttpStatusCode.BadRequest, redeem().status)
    }

    @Test
    fun the_on_request_hook_runs_before_the_request_is_processed() = runTest {
        var seenBefore: Int? = null
        server.onRequest = { seenBefore = server.rows("collection_entry", "alice").size }

        upsert("collection_entry", listOf(entry("m1", 10)))

        assertEquals(0, seenBefore)
        assertEquals(1, server.rows("collection_entry", "alice").size)
    }

    // --- The paid gate (ADR 0019; observed responses in #283) ----------------

    private suspend fun refresh(refreshToken: String): String {
        val response = client.post("http://fake/auth/v1/token?grant_type=refresh_token") {
            header("apikey", "anon")
            setBody(io.ktor.http.content.TextContent("""{"refresh_token":"$refreshToken"}""", io.ktor.http.ContentType.Application.Json))
        }
        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
        return (Json.parseToJsonElement(response.bodyAsText()) as JsonObject).getValue("access_token").jsonPrimitive.content
    }

    private suspend fun selectStatus(table: String, bearer: String): Pair<HttpStatusCode, String> {
        val response = client.get("http://fake/rest/v1/$table?select=*") {
            header("apikey", "anon")
            header("Authorization", "Bearer $bearer")
        }
        return response.status to response.bodyAsText()
    }

    @Test
    fun a_push_without_a_sync_until_claim_is_an_rls_refusal() = runTest {
        val unpaid = server.signUp("bob", entitled = false)

        val response = upsert("collection_entry", listOf(entry("m1", 10)), bearer = unpaid)

        assertEquals(HttpStatusCode.Forbidden, response.status)
        assertTrue(response.bodyAsText().contains("\"code\":\"42501\""), response.bodyAsText())
        assertTrue(server.rows("collection_entry", "bob").isEmpty())
    }

    @Test
    fun a_pull_without_a_sync_until_claim_is_a_silent_empty_200() = runTest {
        server.seed("collection_entry", "bob", entry("m1", 10))
        val unpaid = server.signUp("bob", entitled = false)

        assertEquals(HttpStatusCode.OK to "[]", selectStatus("collection_entry", unpaid))
    }

    @Test
    fun a_claim_in_the_past_counts_as_no_claim() = runTest {
        val lapsed = FakeSupabaseServer.accessToken("carol", syncUntil = "1970-01-01T00:00:01Z")
        server.signUp("carol", accessToken = lapsed)

        assertEquals(HttpStatusCode.Forbidden, upsert("collection_entry", listOf(entry("m1", 10)), bearer = lapsed).status)
    }

    @Test
    fun a_grant_reaches_only_tokens_minted_after_it() = runTest {
        val before = server.signUp("bob", entitled = false)
        server.grantEntitlement("bob")

        assertEquals(HttpStatusCode.Forbidden, upsert("collection_entry", listOf(entry("m1", 10)), bearer = before).status, "a token keeps the claim it was minted with")
        val after = refresh("refresh-bob")
        assertEquals(HttpStatusCode.NoContent, upsert("collection_entry", listOf(entry("m1", 10)), bearer = after).status)
    }

    @Test
    fun a_grant_with_an_end_mints_that_instant_and_an_ended_one_mints_none() = runTest {
        server.signUp("bob", entitled = false)
        server.grantEntitlement("bob", expiresAtEpochMs = serverNow + 60_000L)
        val live = refresh("refresh-bob")
        assertEquals(HttpStatusCode.NoContent, upsert("collection_entry", listOf(entry("m1", 10)), bearer = live).status)

        serverNow += 120_000L
        assertEquals(HttpStatusCode.Forbidden, upsert("collection_entry", listOf(entry("m2", 10)), bearer = live).status, "the claim itself has passed")
    }

    @Test
    fun the_entitlement_row_is_readable_by_its_owner_and_never_writable() = runTest {
        val unpaid = server.signUp("bob", entitled = false)
        assertEquals(HttpStatusCode.OK to "[]", selectStatus("entitlement", unpaid), "never paid: no row, and readable without a claim")

        server.grantEntitlement("bob", expiresAtEpochMs = 1_762_647_375_289L)
        val (status, body) = selectStatus("entitlement", unpaid)
        assertEquals(HttpStatusCode.OK, status)
        assertEquals("""[{"active":true,"expires_at":"2025-11-09T00:16:15.289+00:00"}]""", body)

        val write = client.post("http://fake/rest/v1/entitlement") {
            header("apikey", "anon")
            header("Authorization", "Bearer $unpaid")
            setBody(io.ktor.http.content.TextContent("""[{"active":true}]""", io.ktor.http.ContentType.Application.Json))
        }
        assertEquals(HttpStatusCode.Forbidden, write.status)
        assertTrue(write.bodyAsText().contains("42501"))
    }

    @Test
    fun delete_account_removes_the_user_and_its_rows_and_a_later_push_is_a_409() = runTest {
        upsert("collection_entry", listOf(entry("m1", 10)))

        val response = client.post("http://fake/functions/v1/delete-account") {
            header("apikey", "anon")
            header("Authorization", "Bearer $token")
        }

        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals("""{"deleted":"alice"}""", response.bodyAsText())
        assertTrue(server.isDeleted("alice"))
        assertTrue(server.rows("collection_entry", "alice").isEmpty())
        val push = upsert("collection_entry", listOf(entry("m2", 10)))
        assertEquals(HttpStatusCode.Conflict, push.status)
        assertTrue(push.bodyAsText().contains("23503"))
    }

    @Test
    fun delete_account_without_a_user_token_is_a_401() = runTest {
        val response = client.post("http://fake/functions/v1/delete-account") { header("apikey", "anon") }

        assertEquals(HttpStatusCode.Unauthorized, response.status)
        assertTrue(!server.isDeleted("alice"))
    }

    private companion object {
        const val MINUTE = 60_000L
        const val DAY = 86_400_000L
    }
}
