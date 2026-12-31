package com.codingpit.muviss.feature.settings.data

import app.cash.sqldelight.async.coroutines.awaitAsOne
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlCursor
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.db.SqlPreparedStatement
import com.codingpit.muviss.core.common.AppDispatchers
import com.codingpit.muviss.core.common.AppVersion
import com.codingpit.muviss.core.database.MuvissDatabase
import com.codingpit.muviss.core.testing.FakeClock
import com.codingpit.muviss.core.testing.inMemoryDatabase
import com.codingpit.muviss.core.testing.inMemoryDriver
import com.codingpit.muviss.feature.settings.domain.MutedGenreEntry
import com.codingpit.muviss.feature.settings.domain.MutedGenresCodec
import com.codingpit.muviss.models.GenreKey
import com.codingpit.muviss.models.MediaType
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The Muted Genres store (ADR 0036, #644): the conversion from the legacy string from each state a device can be in,
 * the first explicit change, and the export that derives the legacy string from the effective set.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class MutedGenresStoreTest {

    private val dispatchers = object : AppDispatchers {
        override val default = UnconfinedTestDispatcher()
        override val io = default
    }

    private val talk = MutedGenreEntry(GenreKey(MediaType.TV, "10767"), "Talk")
    private val news = MutedGenreEntry(GenreKey(MediaType.TV, "10763"), "News")
    private val reality = MutedGenreEntry(GenreKey(MediaType.TV, "10764"), "Reality")
    private val horror = MutedGenreEntry(GenreKey(MediaType.MOVIE, "27"), "Horror")

    private suspend fun database(): MuvissDatabase = inMemoryDatabase().also { it.appSettingsQueries.ensureRow() }

    private suspend fun MuvissDatabase.setLegacy(value: String) = appSettingsQueries.updateMutedGenres(value)

    private fun repository(database: MuvissDatabase) = SqlDelightSettingsRepository(
        database.appSettingsQueries,
        ExportQueries(database),
        dispatchers,
        FakeClock(1_000L),
        AppVersion("1", 1L),
        database,
    )

    /** #1752: a pull can write a decision stamped ahead of this clock, and the server drops an older write without saying so. */
    @Test
    fun `a choice over a decision stamped ahead of this clock is stamped after it`() = runTest {
        val database = database()
        val store = MutedGenresStore(database)
        store.choose(horror.key, horror.name, muted = true, nowEpochMs = 5_000L)
        val marker = database.mutedGenreChoiceQueries.select().executeAsOne()

        store.choose(horror.key, horror.name, muted = false, nowEpochMs = 1_000L)

        assertEquals(5_001L, database.mutedGenreQueries.selectAll().executeAsList().single().updatedAtEpochMs)
        assertEquals(marker, database.mutedGenreChoiceQueries.select().executeAsOne(), "the marker keeps the first choice")

        store.choose(horror.key, horror.name, muted = true, nowEpochMs = 9_000L)
        assertEquals(9_000L, database.mutedGenreQueries.selectAll().executeAsList().single().updatedAtEpochMs)
    }

    @Test
    fun `the snapshot reads the marker and its decisions as one state, and the effective set follows it`() = runTest {
        val driver = inMemoryDriver { TransactionReadCheckingDriver(it) }
        val database = MuvissDatabase(driver).also { it.appSettingsQueries.ensureRow() }
        val store = MutedGenresStore(database)
        store.choose(talk.key, talk.name, muted = true, nowEpochMs = 5L)

        driver.watching = true
        val snapshot = store.snapshot()
        driver.watching = false

        // Both SELECTs must run inside the snapshot's transaction; a read outside it can pair a marker with rows
        // from another write (#814). Checked on the driver, because the values alone are the same either way.
        assertEquals(setOf(TransactionReadCheckingDriver.MARKER, TransactionReadCheckingDriver.DECISIONS), driver.readsSeen, "the snapshot reads the marker and the decisions")
        assertEquals(emptyList(), driver.readsOutsideTransaction, "no read of the snapshot runs outside its transaction")
        assertTrue(snapshot.choice != null, "the first choice writes the marker in the same read")
        assertEquals(listOf(talk.key), snapshot.rows.map { GenreKey(MediaType.entries.first { t -> t.wireName == it.mediaType }, it.genreId.toString()) })
        assertEquals(store.effective(), snapshot.effective, "the snapshot and a separate read derive the same set")
        assertTrue(talk in snapshot.effective, "a muted genre is in the effective set the export and the flow derive")
    }

    @Test
    fun `a device that never chose keeps the code defaults and gets no marker`() = runTest {
        val database = database()

        database.setLegacy(MutedGenresCodec.encode(MutedGenresCodec.DEFAULTS))
        MutedGenresStore(database).convertLegacy()

        assertNull(database.mutedGenreChoiceQueries.select().executeAsOneOrNull())
        assertTrue(database.mutedGenreQueries.selectAll().executeAsList().isEmpty())
        assertEquals(MutedGenresCodec.DEFAULTS, MutedGenresStore(database).effective())
    }

    @Test
    fun `a device that muted nothing converts to a marker with a tombstone for every default`() = runTest {
        val database = database()
        database.setLegacy("")

        MutedGenresStore(database).convertLegacy()

        assertTrue(database.mutedGenreChoiceQueries.select().executeAsOne().isDirty)
        assertEquals(listOf("10763", "10764", "10767"), database.mutedGenreQueries.selectAll().executeAsList().map { it.genreId.toString() }.sorted())
        assertTrue(database.mutedGenreQueries.selectAll().executeAsList().all { it.deleted && it.updatedAtEpochMs == 0L && it.isDirty })
        assertEquals(emptyList(), MutedGenresStore(database).effective())
    }

    @Test
    fun `a custom list converts to live rows for the non-defaults and tombstones for the defaults it leaves out`() = runTest {
        val database = database()
        database.setLegacy("movie:27:Horror;tv:10767:Talk")

        MutedGenresStore(database).convertLegacy()

        assertEquals(listOf(talk, horror), MutedGenresStore(database).effective())
        val rows = database.mutedGenreQueries.selectAll().executeAsList().associateBy { it.genreId }
        assertEquals(false, rows.getValue(27L).deleted)
        assertNull(rows[10767L], "Talk is a default the list keeps, so it needs no row: the marker's snapshot mutes it")
        assertEquals(true, rows.getValue(10763L).deleted, "News is a default the string leaves out, so it is unmuted")
        assertEquals(true, rows.getValue(10764L).deleted, "Reality is a default the string leaves out, so it is unmuted")
    }

    @Test
    fun `a string equal to the defaults gets no marker, so the device keeps following future defaults`() = runTest {
        val database = database()
        database.setLegacy("tv:10764:Reality;tv:10767:Talk;tv:10763:News")

        MutedGenresStore(database).convertLegacy()

        assertNull(database.mutedGenreChoiceQueries.select().executeAsOneOrNull())
    }

    @Test
    fun `the conversion runs once and the legacy string is left at its default after it`() = runTest {
        val database = database()
        val store = MutedGenresStore(database)
        database.setLegacy("movie:27:Horror")
        store.convertLegacy()

        // The pin, not the column default, is what must have reset the string.
        assertEquals(MutedGenresCodec.encode(MutedGenresCodec.DEFAULTS), database.appSettingsQueries.selectSettings().executeAsOne().mutedGenres)

        // A later "Replace with <account>'s library" clears the marker. The string must not bring the old list back.
        database.mutedGenreChoiceQueries.deleteAll()
        database.mutedGenreQueries.deleteAll()
        store.convertLegacy()

        assertNull(database.mutedGenreChoiceQueries.select().executeAsOneOrNull())
        assertEquals(MutedGenresCodec.DEFAULTS, store.effective())
    }

    @Test
    fun `an account discard between the first read and the conversion leaves the previous list unconverted`() = runTest {
        // The cheap read outside the transaction sees the custom list; an account discard then deletes the marker
        // and resets the string before the conversion's transaction opens (#814). The conversion must read the
        // string again inside it, or it would convert the previous account's list after the discard.
        val defaults = MutedGenresCodec.encode(MutedGenresCodec.DEFAULTS)
        val driver = inMemoryDriver { DiscardAfterFirstSettingsRead(it, defaults) }
        val database = MuvissDatabase(driver).also { it.appSettingsQueries.ensureRow() }
        database.setLegacy("movie:27:Horror")
        driver.armed = true

        MutedGenresStore(database).convertLegacy()

        assertTrue(driver.fired, "the discard ran in the gap")
        assertNull(database.mutedGenreChoiceQueries.select().executeAsOneOrNull(), "nothing was converted after the discard")
        assertTrue(database.mutedGenreQueries.selectAll().executeAsList().isEmpty())
    }

    /**
     * Records each read of the Muted Genres tables while [watching] is set, and whether it ran inside a transaction.
     * A snapshot that drops its transaction still returns the same values, so only this can fail it.
     */
    private class TransactionReadCheckingDriver(private val delegate: SqlDriver) : SqlDriver by delegate {
        var watching = false
        val readsSeen = mutableSetOf<String>()
        val readsOutsideTransaction = mutableListOf<String>()

        override fun <R> executeQuery(
            identifier: Int?,
            sql: String,
            mapper: (SqlCursor) -> QueryResult<R>,
            parameters: Int,
            binders: (SqlPreparedStatement.() -> Unit)?,
        ): QueryResult<R> {
            val table = when {
                sql.contains("FROM mutedGenreChoice") -> MARKER
                FROM_DECISIONS.containsMatchIn(sql) -> DECISIONS
                else -> null
            }
            if (watching && table != null) {
                readsSeen += table
                if (delegate.currentTransaction() == null) readsOutsideTransaction += table
            }
            return delegate.executeQuery(identifier, sql, mapper, parameters, binders)
        }

        companion object {
            const val MARKER = "mutedGenreChoice"
            const val DECISIONS = "mutedGenre"
            private val FROM_DECISIONS = Regex("FROM mutedGenre\\s")
        }
    }

    /** Resets the legacy string, as an account discard does, right after the first settings read outside a transaction. */
    private class DiscardAfterFirstSettingsRead(private val delegate: SqlDriver, private val defaults: String) : SqlDriver by delegate {
        var armed = false
        var fired = false
            private set

        override fun <R> executeQuery(
            identifier: Int?,
            sql: String,
            mapper: (SqlCursor) -> QueryResult<R>,
            parameters: Int,
            binders: (SqlPreparedStatement.() -> Unit)?,
        ): QueryResult<R> {
            val result = delegate.executeQuery(identifier, sql, mapper, parameters, binders)
            val pending = armed && !fired
            if (pending && delegate.currentTransaction() == null && sql.contains("FROM appSettings")) discard()
            return result
        }

        private fun discard() {
            fired = true
            delegate.execute(null, "UPDATE appSettings SET mutedGenres = '$defaults' WHERE id = 0", 0)
        }
    }

    @Test
    fun `a genre id that is not a number is skipped by the conversion instead of throwing`() = runTest {
        val database = database()

        database.setLegacy("tv:abc:Broken;movie:27:Horror")
        MutedGenresStore(database).convertLegacy()

        // The broken entry writes nothing; Horror is live, and the three defaults it leaves out are tombstoned.
        assertEquals(4, database.mutedGenreQueries.selectAll().executeAsList().size)
        assertEquals(false, database.mutedGenreQueries.selectOne("movie", 27L).executeAsOne().deleted)
        assertEquals(true, database.mutedGenreQueries.selectOne("tv", 10767L).executeAsOne().deleted)
    }

    @Test
    fun `a restored marker with a zero-padded or signed genre id is unmuted by the canonical decision`() = runTest {
        val database = database()
        database.mutedGenreChoiceQueries.upsert(defaultsAtChoice = "tv:010767:Talk;movie:+27:Horror", updatedAtEpochMs = 1_000L, isDirty = false)
        val store = MutedGenresStore(database)
        assertEquals(setOf(GenreKey(MediaType.TV, "10767"), GenreKey(MediaType.MOVIE, "27")), store.effective().map { it.key }.toSet())

        // Unmute writes the canonical keys; the marker's spellings must match them, or the genres stay muted.
        store.choose(GenreKey(MediaType.TV, "10767"), "Talk", muted = false, nowEpochMs = 5_000L)
        store.choose(GenreKey(MediaType.MOVIE, "27"), "Horror", muted = false, nowEpochMs = 5_000L)

        assertEquals(emptyList(), store.effective())
        assertEquals("tv:010767:Talk;movie:+27:Horror", database.mutedGenreChoiceQueries.select().executeAsOne().defaultsAtChoice, "the stored marker is left as it was restored")
    }

    @Test
    fun `two writes to the same genre in one millisecond get distinct stamps, the later one higher`() = runTest {
        val database = database()
        val store = MutedGenresStore(database)

        store.choose(talk.key, "Talk", muted = false, nowEpochMs = 5_000L)
        store.choose(talk.key, "Talk", muted = true, nowEpochMs = 5_000L)

        val row = database.mutedGenreQueries.selectOne("tv", 10767L).executeAsOne()
        assertEquals(5_001L, row.updatedAtEpochMs)
        assertEquals(false, row.deleted)
    }

    @Test
    fun `the first explicit change writes the marker and one decision, never the defaults`() = runTest {
        val database = database()
        val store = MutedGenresStore(database)

        store.choose(talk.key, "Talk", muted = false, nowEpochMs = 5_000L)

        assertEquals(MutedGenresCodec.encode(MutedGenresCodec.DEFAULTS), database.mutedGenreChoiceQueries.select().executeAsOne().defaultsAtChoice)
        assertTrue(database.mutedGenreChoiceQueries.select().executeAsOne().isDirty, "the first choice's marker is sent, not kept local")
        val rows = database.mutedGenreQueries.selectAll().executeAsList()
        assertTrue(rows.single().isDirty, "the first choice's decision is sent, not kept local")
        assertEquals(1, rows.size, "only the genre that changed is written")
        assertEquals(true, rows.single().deleted)
        assertEquals(5_000L, rows.single().updatedAtEpochMs)
        assertEquals(listOf(news, reality), store.effective())
    }

    @Test
    fun `a later change writes only its own decision and keeps the marker it has`() = runTest {
        val database = database()
        val store = MutedGenresStore(database)
        store.choose(talk.key, "Talk", muted = false, nowEpochMs = 5_000L)

        store.choose(horror.key, "Horror", muted = true, nowEpochMs = 6_000L)

        assertEquals(2, database.mutedGenreQueries.selectAll().executeAsList().size)
        assertEquals(5_000L, database.mutedGenreChoiceQueries.select().executeAsOne().updatedAtEpochMs)
        assertEquals(setOf(news, reality, horror), store.effective().toSet())
    }

    @Test
    fun `the export derives the legacy string from the effective set, converting a device that has not yet`() = runTest {
        val database = database()
        database.setLegacy("movie:27:Horror")
        // The decisions say Talk is unmuted, so the effective set is News and Reality: the column must not be exported.
        MutedGenresStore(database).choose(talk.key, "Talk", muted = false, nowEpochMs = 5_000L)

        val export = repository(database).exportData()

        val settings = Json.parseToJsonElement(export).jsonObject.getValue("settings").jsonObject
        assertEquals(MutedGenresCodec.encode(listOf(news, reality)), settings.getValue("mutedGenres").jsonPrimitive.content)
    }

    @Test
    fun `the first export of an unconverted custom list exports that list, not the defaults`() = runTest {
        // No observe, no choose: nothing has converted the string yet, so only the export's own conversion does.
        val database = database()
        database.setLegacy("movie:27:Horror")

        val export = repository(database).exportData()

        val parsed = Json.parseToJsonElement(export).jsonObject
        assertEquals(MutedGenresCodec.encode(listOf(horror)), parsed.getValue("settings").jsonObject.getValue("mutedGenres").jsonPrimitive.content)
        assertEquals(0L, parsed.getValue("mutedGenreChoice").jsonObject.getValue("updatedAtEpochMs").jsonPrimitive.content.toLong(), "the converted marker")
        assertEquals(false, database.mutedGenreQueries.selectOne("movie", 27L).executeAsOne().deleted, "Horror converted to a live decision")
    }

    @Test
    fun `the export keeps tombstones so a backup carries an unmute`() = runTest {
        val database = database()
        MutedGenresStore(database).choose(talk.key, "Talk", muted = false, nowEpochMs = 5_000L)

        val export = repository(database).exportData()

        val decisions = Json.parseToJsonElement(export).jsonObject.getValue("mutedGenres").jsonArray
        assertTrue(decisions.any { it.jsonObject.getValue("deleted").jsonPrimitive.boolean }, "the unmute is carried, as a tombstone")
        assertEquals(1, decisions.size)
    }
}
