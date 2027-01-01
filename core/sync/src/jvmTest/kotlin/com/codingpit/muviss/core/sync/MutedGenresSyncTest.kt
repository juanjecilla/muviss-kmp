package com.codingpit.muviss.core.sync

import app.cash.sqldelight.async.coroutines.await
import com.codingpit.muviss.core.testing.FakeSupabaseServer
import com.codingpit.muviss.core.testing.inMemoryDatabase
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Sync coverage for Muted Genres (ADR 0036, #644): the choice marker and the decisions over its defaults. Two real
 * [TestDevice]s share one [FakeSupabaseServer]. The defaults are a string in the codec's format, as the marker stores.
 */
class MutedGenresSyncTest {

    private val server = FakeSupabaseServer()

    private fun device() = TestDevice(server, userId = ACCOUNT)

    /** A device's first explicit choice, as the store writes it: the marker, then the one decision. */
    private suspend fun TestDevice.choose(mediaType: String, genreId: Long, name: String, muted: Boolean, at: Long) {
        chooseUnder(DEFAULTS, at)
        database.mutedGenreQueries.upsert(mediaType = mediaType, genreId = genreId, name = name, deleted = !muted, isDirty = true, updatedAtEpochMs = at)
    }

    /** The marker alone, written at the first choice under [defaults] (a device whose code defaults differ). */
    private suspend fun TestDevice.chooseUnder(defaults: String, at: Long) {
        if (database.mutedGenreChoiceQueries.select().executeAsOneOrNull() == null) {
            database.mutedGenreChoiceQueries.upsert(defaultsAtChoice = defaults, updatedAtEpochMs = at, isDirty = true)
        }
    }

    /** A legacy conversion's marker, stamped 0 and dirty (ADR 0036). */
    private suspend fun TestDevice.convertedMarker(defaults: String = DEFAULTS) {
        database.mutedGenreChoiceQueries.upsert(defaultsAtChoice = defaults, updatedAtEpochMs = 0L, isDirty = true)
    }

    private fun TestDevice.marker() = database.mutedGenreChoiceQueries.select().executeAsOneOrNull()

    private fun TestDevice.decision(genreId: Long, mediaType: String = "tv") = database.mutedGenreQueries.selectOne(mediaType, genreId).executeAsOneOrNull()

    private fun accountDecisions(): List<JsonObject> = server.rows("muted_genre", ACCOUNT)

    private fun accountDecision(mediaType: String, genreId: Long): JsonObject? = server.row("muted_genre", ACCOUNT, "$mediaType|$genreId")

    private fun accountMarker(): JsonObject? = server.rows("muted_genre_choice", ACCOUNT).singleOrNull()

    private fun JsonObject.text(column: String): String = getValue(column).jsonPrimitive.content

    @Test
    fun `an_unmute_on_one_device_is_not_undone_when_a_fresh_device_mutes_another_genre`() = runTest {
        // A unmutes Talk at t1, a default. A fresh B mutes Horror later. Under decisions B pushes its marker and
        // the Horror row, and nothing about Talk, so A's unmute survives both syncs.
        val a = device()
        a.database.mutedGenreChoiceQueries.upsert(defaultsAtChoice = DEFAULTS, updatedAtEpochMs = 1_000L, isDirty = true)
        a.database.mutedGenreQueries.upsert(mediaType = "tv", genreId = TALK, name = "Talk", deleted = true, isDirty = true, updatedAtEpochMs = 1_000L)
        a.sync()

        val b = device()
        b.choose(mediaType = "movie", genreId = HORROR, name = "Horror", muted = true, at = 2_000L)
        b.sync()
        a.sync()

        assertTrue(a.decision(TALK)?.deleted == true, "A still has Talk unmuted")
        assertEquals("1000", accountDecision("tv", TALK)?.getValue("updated_at_epoch_ms")?.jsonPrimitive?.content)
        assertNull(accountDecision("tv", NEWS), "B pushed nothing about News")
        assertNull(accountDecision("tv", REALITY), "B pushed nothing about Reality")
        assertEquals("movie", accountDecision("movie", HORROR)?.text("media_type"))
    }

    @Test
    fun `a_device_that_never_chose_pushes_no_decisions_and_no_marker`() = runTest {
        val fresh = device()

        fresh.sync()

        assertTrue(accountDecisions().isEmpty())
        assertNull(accountMarker())
    }

    @Test
    fun `a_decision_made_on_both_devices_resolves_by_stamp`() = runTest {
        val a = device()
        a.choose(mediaType = "tv", genreId = TALK, name = "Talk", muted = false, at = 1_000L)
        a.sync()

        val b = device()
        b.choose(mediaType = "tv", genreId = TALK, name = "Talk", muted = true, at = 3_000L)
        b.sync()
        a.sync()

        assertFalse(a.decision(TALK)?.deleted ?: true, "the later mute wins on A too")
    }

    @Test
    fun `a_tombstone_propagates_so_an_unmute_reaches_the_other_device`() = runTest {
        val a = device()
        a.choose(mediaType = "tv", genreId = NEWS, name = "News", muted = false, at = 1_000L)
        a.sync()

        val b = device()
        b.sync()

        assertTrue(b.decision(NEWS)?.deleted == true)
        assertFalse(b.decision(NEWS)?.isDirty ?: true, "a pulled decision is the account's, not a change")
    }

    @Test
    fun `a_converted_marker_is_replaced_by_the_account_marker_never_pushed_over_it`() = runTest {
        val a = device()
        a.choose(mediaType = "tv", genreId = TALK, name = "Talk", muted = false, at = 1_000L)
        a.sync()

        val b = device()
        b.convertedMarker()
        server.clearRecordedRequests()
        b.sync()

        // The account's marker is read before anything is written: no write to the marker table at all, so the
        // stamp-0 copy never reaches the server to be discarded (the pre-push read, ADR 0036).
        assertTrue(server.requestsTo("muted_genre_choice").none { it.method != "GET" }, "a marker write before the pre-push read")
        assertEquals(1_000L, b.database.mutedGenreChoiceQueries.select().executeAsOne().updatedAtEpochMs)
        assertEquals(1_000L, accountMarker()?.getValue("updated_at_epoch_ms")?.jsonPrimitive?.content?.toLong())
    }

    /**
     * The settings store's legacy conversion, as `:app:shared` binds it (#644): only while there is no marker, the
     * marker and the listed genre at stamp `0`, the defaults it dropped as tombstones. Records how many requests
     * had reached the marker table when it ran.
     */
    private fun TestDevice.legacyListWithHorror(seenMarkerRequests: MutableList<Int>) {
        localConversion = PendingLocalConversion {
            seenMarkerRequests += server.requestsTo("muted_genre_choice").size
            if (database.mutedGenreChoiceQueries.select().executeAsOneOrNull() != null) return@PendingLocalConversion
            database.transaction {
                database.mutedGenreChoiceQueries.upsert(defaultsAtChoice = DEFAULTS, updatedAtEpochMs = 0L, isDirty = true)
                database.mutedGenreQueries.upsert(mediaType = "movie", genreId = HORROR, name = "Horror", deleted = false, isDirty = true, updatedAtEpochMs = 0L)
                listOf(TALK to "Talk", NEWS to "News", REALITY to "Reality").forEach { (id, name) ->
                    database.mutedGenreQueries.upsert(mediaType = "tv", genreId = id, name = name, deleted = true, isDirty = true, updatedAtEpochMs = 0L)
                }
            }
        }
    }

    @Test
    fun `a_legacy_list_is_converted_before_the_account_marker_is_pulled`() = runTest {
        // The account already has a marker from another device. B still holds a custom legacy list (Horror only).
        // Were the account's marker applied first, the conversion would find a marker and keep nothing (#644).
        val a = device()
        a.choose(mediaType = "tv", genreId = NEWS, name = "News", muted = true, at = 1_000L)
        a.sync()

        val b = device()
        val seenMarkerRequests = mutableListOf<Int>()
        b.legacyListWithHorror(seenMarkerRequests)
        server.clearRecordedRequests()
        b.sync()

        assertEquals(listOf(0), seenMarkerRequests, "the conversion runs once, before any request to the marker table")
        assertEquals(1_000L, b.database.mutedGenreChoiceQueries.select().executeAsOne().updatedAtEpochMs, "the account's marker wins")
        assertEquals(false, b.database.mutedGenreQueries.selectOne("movie", HORROR).executeAsOneOrNull()?.deleted, "B's legacy Horror mute survives")
        assertEquals("false", accountDecision("movie", HORROR)?.text("deleted"), "and reaches the account")
    }

    @Test
    fun `a_converted_marker_is_pushed_when_the_account_has_none`() = runTest {
        val b = device()
        b.convertedMarker()

        b.sync()

        assertEquals(DEFAULTS, accountMarker()?.text("defaults_at_choice"))
        assertFalse(b.database.mutedGenreChoiceQueries.select().executeAsOne().isDirty)
    }

    @Test
    fun `a_marker_written_after_the_pre_push_read_waits_for_the_next_cycle`() = runTest {
        // The account has A's marker. B has not chosen when its cycle starts, so the pre-push read finds nothing
        // to read for; B's first choice lands while an earlier table's push is on the wire (#814).
        val a = device()
        a.choose(mediaType = "tv", genreId = TALK, name = "Talk", muted = false, at = 1_000L)
        a.sync()

        val b = device()
        b.saveEntry("tmdb:movie:1", updatedAt = 1_500L, favorite = false)
        var chose = false
        server.onRequest = { request ->
            if (request.isUpsert && request.table == "collection_entry" && !chose) {
                chose = true
                b.choose(mediaType = "movie", genreId = HORROR, name = "Horror", muted = true, at = 2_000L)
            }
        }
        server.clearRecordedRequests()
        b.sync()
        server.onRequest = null

        assertTrue(chose, "the choice landed mid-push")
        assertTrue(server.requestsTo("muted_genre_choice").none { it.isUpsert }, "a marker the pre-push read never saw is not sent")
        assertEquals(1_000L, accountMarker()?.getValue("updated_at_epoch_ms")?.jsonPrimitive?.content?.toLong())
        // The same cycle's pull then brings A's marker, the earlier choice, and it replaces B's unsent one (#813).
        assertEquals(1_000L, b.marker()?.updatedAtEpochMs, "B adopted the earlier choice")
        assertFalse(b.marker()!!.isDirty)

        b.sync()

        assertEquals(1_000L, accountMarker()?.getValue("updated_at_epoch_ms")?.jsonPrimitive?.content?.toLong())
        assertTrue(server.requestsTo("muted_genre_choice").none { it.isUpsert }, "nothing of B's later marker is ever sent")
    }

    @Test
    fun `a_seeded_decision_without_deleted_is_a_live_decision_as_the_migration_defaults_it`() = runTest {
        // `deleted boolean not null default false` in the migration: the fake must accept what the database accepts.
        server.seed(
            "muted_genre",
            ACCOUNT,
            JsonObject(
                mapOf(
                    "media_type" to JsonPrimitive("movie"),
                    "genre_id" to JsonPrimitive(HORROR),
                    "name" to JsonPrimitive("Horror"),
                    "updated_at_epoch_ms" to JsonPrimitive(1_000L),
                ),
            ),
        )
        val b = device()

        b.sync()

        assertEquals(false, b.database.mutedGenreQueries.selectOne("movie", HORROR).executeAsOneOrNull()?.deleted)
    }

    @Test
    fun `the_device_that_chose_first_keeps_its_snapshot_when_a_later_device_pushes_after_it`() = runTest {
        // #813 / ADR 0036: A chose at 1_000 under the defaults it had. B chose at 2_000 under newer defaults. The
        // earliest choice is the account's marker, so B adopts A's snapshot and nothing of B's replaces it.
        val a = device()
        a.chooseUnder(DEFAULTS, at = 1_000L)
        a.choose(mediaType = "tv", genreId = TALK, name = "Talk", muted = false, at = 1_000L)
        a.sync()

        val b = device()
        b.chooseUnder(DEFAULTS_NEWER, at = 2_000L)
        b.choose(mediaType = "movie", genreId = HORROR, name = "Horror", muted = true, at = 2_000L)
        b.sync()
        a.sync()

        assertEquals(DEFAULTS, accountMarker()?.text("defaults_at_choice"))
        assertEquals(1_000L, accountMarker()?.getValue("updated_at_epoch_ms")?.jsonPrimitive?.content?.toLong())
        assertEquals(DEFAULTS, b.marker()?.defaultsAtChoice, "B adopted the earlier snapshot")
        assertEquals(DEFAULTS, a.marker()?.defaultsAtChoice)
    }

    @Test
    fun `the_device_that_chose_first_keeps_its_snapshot_when_it_syncs_after_a_later_device`() = runTest {
        // The same two choices, pushed the other way round: the later marker reaches the server first, and the
        // earlier one must still replace it there and on the later device.
        val b = device()
        b.chooseUnder(DEFAULTS_NEWER, at = 2_000L)
        b.choose(mediaType = "movie", genreId = HORROR, name = "Horror", muted = true, at = 2_000L)
        b.sync()

        val a = device()
        a.chooseUnder(DEFAULTS, at = 1_000L)
        a.choose(mediaType = "tv", genreId = TALK, name = "Talk", muted = false, at = 1_000L)
        a.sync()
        b.sync()

        assertEquals(DEFAULTS, accountMarker()?.text("defaults_at_choice"))
        assertEquals(DEFAULTS, b.marker()?.defaultsAtChoice, "B's pull replaced its later marker")
        assertEquals(1_000L, b.marker()?.updatedAtEpochMs)
    }

    @Test
    fun `a_dirty_earlier_marker_is_kept_and_pushed_over_a_later_account_marker`() = runTest {
        // The account holds a later marker. A's earlier one is unsent: the pre-push read does not replace it, and it
        // reaches the server, which keeps the earlier choice (#813).
        val b = device()
        b.chooseUnder(DEFAULTS_NEWER, at = 2_000L)
        b.choose(mediaType = "movie", genreId = HORROR, name = "Horror", muted = true, at = 2_000L)
        b.sync()

        val a = device()
        a.chooseUnder(DEFAULTS, at = 1_000L)
        a.sync()

        assertEquals(DEFAULTS, accountMarker()?.text("defaults_at_choice"))
        assertEquals(1_000L, accountMarker()?.getValue("updated_at_epoch_ms")?.jsonPrimitive?.content?.toLong())
        assertEquals(DEFAULTS, a.marker()?.defaultsAtChoice)
        assertFalse(a.marker()?.isDirty ?: true, "the push cleared A's marker")
    }

    @Test
    fun `a_clean_earlier_marker_the_account_overwrote_is_sent_back_and_the_account_keeps_it`() = runTest {
        // A chose at 1_000 and synced: the account and A agree, and A's marker is clean. A later snapshot then
        // replaced it on the account under the previous last-write-wins trigger. A's pull must not leave it there
        // clean: it marks the earlier marker dirty, the next cycle sends it, and the server keeps it (#813).
        val a = device()
        a.chooseUnder(DEFAULTS, at = 1_000L)
        a.choose(mediaType = "tv", genreId = TALK, name = "Talk", muted = false, at = 1_000L)
        a.sync()
        assertFalse(a.marker()?.isDirty ?: true, "A's marker is clean once the account holds it")

        server.replaceAsLegacyWrite(
            "muted_genre_choice",
            ACCOUNT,
            JsonObject(
                mapOf(
                    "defaults_at_choice" to JsonPrimitive(DEFAULTS_NEWER),
                    "updated_at_epoch_ms" to JsonPrimitive(2_000L),
                ),
            ),
        )

        a.sync()
        assertEquals(DEFAULTS_NEWER, accountMarker()?.text("defaults_at_choice"), "the first cycle only pulls the later one")
        assertEquals(DEFAULTS, a.marker()?.defaultsAtChoice, "A keeps its earlier snapshot")
        assertTrue(a.marker()?.isDirty == true, "the earlier marker is queued to be sent")

        a.sync()
        assertEquals(DEFAULTS, accountMarker()?.text("defaults_at_choice"), "the account takes the earlier snapshot back")
        assertEquals(1_000L, accountMarker()?.getValue("updated_at_epoch_ms")?.jsonPrimitive?.content?.toLong())
        assertEquals(DEFAULTS, a.marker()?.defaultsAtChoice)
        assertFalse(a.marker()?.isDirty ?: true, "the push cleared A's marker")

        // An equal marker is not marked again: a further cycle sends nothing for it.
        server.clearRecordedRequests()
        a.sync()
        assertTrue(server.requestsTo("muted_genre_choice").none { it.isUpsert }, "no push loop on an equal marker")
    }

    @Test
    fun `an_acknowledgement_clears_only_the_snapshot_that_was_sent_even_under_the_same_stamp`() = runTest {
        // A backup restore commits a different marker under the stamp the push carried. The acknowledgement names
        // the snapshot it sent, so the restored one stays dirty and reaches the account (#813).
        val a = device()
        a.database.mutedGenreChoiceQueries.upsert(defaultsAtChoice = DEFAULTS_NEWER, updatedAtEpochMs = 1_000L, isDirty = true)

        a.database.mutedGenreChoiceQueries.clearDirty(updatedAtEpochMs = 1_000L, defaultsAtChoice = DEFAULTS)
        assertTrue(a.marker()?.isDirty == true, "a different snapshot under the sent stamp stays dirty")

        a.database.mutedGenreChoiceQueries.clearDirty(updatedAtEpochMs = 1_000L, defaultsAtChoice = DEFAULTS_NEWER)
        assertFalse(a.marker()?.isDirty == true, "the sent snapshot is cleared")
    }

    @Test
    fun `a_dated_choice_wins_over_a_legacy_marker_stamped_zero_in_either_order`() = runTest {
        // Rule A (#813): a legacy conversion is undated and yields to any dated choice, as under last-write-wins.
        val a = device()
        a.convertedMarker(defaults = DEFAULTS_NEWER)
        a.sync()
        val b = device()
        b.chooseUnder(DEFAULTS, at = 2_000L)
        b.sync()
        a.sync()

        assertEquals(2_000L, accountMarker()?.getValue("updated_at_epoch_ms")?.jsonPrimitive?.content?.toLong())
        assertEquals(DEFAULTS, a.marker()?.defaultsAtChoice, "A's converted marker gave way to B's dated choice")
        assertEquals(DEFAULTS, b.marker()?.defaultsAtChoice)
    }

    @Test
    fun `a_dated_choice_with_a_lexically_greater_snapshot_beats_a_legacy_marker_even_at_the_largest_stamp`() = runTest {
        // #813 review: stamp 0 must not share an order key with a dated stamp. A dated choice at Long.MAX_VALUE with
        // the lexically greater snapshot still beats the legacy marker, in either order; the server clamps the stamp.
        val a = device()
        a.convertedMarker(defaults = DEFAULTS)
        a.sync()
        val b = device()
        b.chooseUnder(DEFAULTS_NEWER, at = Long.MAX_VALUE)
        b.sync()
        a.sync()

        assertEquals(DEFAULTS_NEWER, accountMarker()?.text("defaults_at_choice"), "the dated choice beat the legacy marker")
        assertEquals(DEFAULTS_NEWER, a.marker()?.defaultsAtChoice)
        assertEquals(DEFAULTS_NEWER, b.marker()?.defaultsAtChoice)
    }

    @Test
    fun `two_legacy_markers_stamped_zero_resolve_to_the_same_snapshot_on_every_device`() = runTest {
        // Two devices converted different legacy lists, both stamped 0. The tie-break is the snapshot itself, so
        // the account and both devices agree on one of them whichever pushes first.
        val a = device()
        a.convertedMarker(defaults = DEFAULTS)
        a.sync()
        val b = device()
        b.convertedMarker(defaults = DEFAULTS_NEWER)
        b.sync()
        a.sync()

        val agreed = accountMarker()?.text("defaults_at_choice")
        assertEquals(minOf(DEFAULTS, DEFAULTS_NEWER), agreed)
        assertEquals(agreed, a.marker()?.defaultsAtChoice)
        assertEquals(agreed, b.marker()?.defaultsAtChoice)
    }

    @Test
    fun `resync_and_discard_treat_the_marker_and_decisions_as_the_account_s`() = runTest {
        val database = inMemoryDatabase()
        database.mutedGenreChoiceQueries.upsert(defaultsAtChoice = DEFAULTS, updatedAtEpochMs = 1_000L, isDirty = false)
        database.mutedGenreQueries.upsert(mediaType = "tv", genreId = TALK, name = "Talk", deleted = true, isDirty = false, updatedAtEpochMs = 1_000L)

        LocalChangeLog(database).markAllDirty()

        assertTrue(database.mutedGenreChoiceQueries.select().executeAsOne().isDirty)
        assertTrue(database.mutedGenreQueries.selectDirty().executeAsList().isNotEmpty())

        LocalChangeLog(database).deleteAllUserData()

        assertNull(database.mutedGenreChoiceQueries.select().executeAsOneOrNull())
        assertTrue(database.mutedGenreQueries.selectAll().executeAsList().isEmpty())
    }

    @Test
    fun `a_project_without_the_muted_tables_defers_their_rows_and_still_syncs_the_rest`() = runTest {
        val b = device()
        b.saveEntry("tmdb:movie:550")
        b.sync()
        server.missingTables = setOf("muted_genre_choice", "muted_genre")
        val a = device()
        a.choose(mediaType = "movie", genreId = HORROR, name = "Horror", muted = true, at = 1_000L)
        a.saveEntry("tmdb:movie:603")
        a.database.appSettingsQueries.ensureRow()
        a.database.appSettingsQueries.updateThemeStamped("DARK", 1_000L).await()

        val outcome = a.sync()

        assertIs<SyncOutcome.Success>(outcome)
        assertEquals(2, server.rows("collection_entry", ACCOUNT).size, "the library's push still lands")
        assertEquals("DARK", server.rows("display_preferences", ACCOUNT).single().text("theme"), "the Display Preferences push still runs")
        assertTrue(a.database.collectionEntryQueries.selectAll().executeAsList().any { it.mediaId == "tmdb:movie:550" }, "the main pull still runs")
        assertTrue(a.database.mutedGenreChoiceQueries.select().executeAsOne().isDirty, "the marker waits, never marked sent")
        assertTrue(a.decision(HORROR, "movie")?.isDirty == true, "the decision waits, never marked sent")
        val cursors = LocalChangeLog(a.database).loadCursors()
        assertFalse(SyncTable.MUTED_GENRE_CHOICE in cursors)
        assertFalse(SyncTable.MUTED_GENRE in cursors)

        server.missingTables = emptySet()
        assertIs<SyncOutcome.Success>(a.sync())

        assertEquals("1000", accountMarker()?.text("updated_at_epoch_ms"))
        assertEquals("movie", accountDecision("movie", HORROR)?.text("media_type"))
        assertFalse(a.database.mutedGenreChoiceQueries.select().executeAsOne().isDirty)
        assertFalse(a.decision(HORROR, "movie")?.isDirty ?: true)
    }

    @Test
    fun `any_other_failure_of_a_muted_push_still_fails_the_cycle`() = runTest {
        val a = device()
        a.choose(mediaType = "movie", genreId = HORROR, name = "Horror", muted = true, at = 1_000L)
        server.failWith(503) { it.isUpsert && it.table == "muted_genre" }

        assertIs<SyncOutcome.Failed>(a.sync())

        assertTrue(a.decision(HORROR, "movie")?.isDirty == true)
    }

    private companion object {
        const val ACCOUNT = "alice"
        const val DEFAULTS = "tv:10767:Talk;tv:10763:News;tv:10764:Reality"
        const val DEFAULTS_NEWER = "tv:10767:Talk;tv:10763:News;tv:10764:Reality;movie:27:Horror"
        const val TALK = 10767L
        const val NEWS = 10763L
        const val REALITY = 10764L
        const val HORROR = 27L
    }
}
