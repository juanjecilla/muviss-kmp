@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.codingpit.muviss.feature.collection.data

import app.cash.sqldelight.Transacter
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.db.SqlPreparedStatement
import com.codingpit.muviss.core.common.AppDispatchers
import com.codingpit.muviss.core.common.epochMsAtStartOfDay
import com.codingpit.muviss.core.database.MuvissDatabase
import com.codingpit.muviss.core.testing.FakeClock
import com.codingpit.muviss.core.testing.inMemoryDatabase
import com.codingpit.muviss.core.testing.inMemoryDriver
import com.codingpit.muviss.models.Episode
import com.codingpit.muviss.models.EpisodeId
import com.codingpit.muviss.models.MediaDetails
import com.codingpit.muviss.models.MediaId
import com.codingpit.muviss.models.MediaSummary
import com.codingpit.muviss.models.ProductionStatus
import com.codingpit.muviss.models.Season
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Undoing a removal (#721) against real SQLite: the entry comes back with what the person said about it and the
 * counts it had, not rebuilt from the details on screen. A plain re-add would reset the user's fields.
 */
class CollectionRestoreTest {

    private lateinit var db: MuvissDatabase
    private lateinit var repository: SqlDelightCollectionRepository
    private lateinit var clock: FakeClock
    private val show = MediaId.tmdbTv("1399")
    private val seasons = listOf(
        Season(1, "S1", listOf(Episode(EpisodeId(show, 1, 1), 1, 1, "Pilot", airDateEpochDay = 100L))),
    )

    @BeforeTest
    fun setUp() {
        db = inMemoryDatabase()
        clock = FakeClock(epochMsAtStartOfDay(150))
        repository = SqlDelightCollectionRepository(db.collectionEntryQueries, RestoreTestDispatchers(UnconfinedTestDispatcher()), clock)
    }

    @Test
    fun removing_then_restoring_keeps_the_favorite_rating_note_add_date_and_stored_counts() = runTest {
        repository.upsertSnapshot(MediaDetails(MediaSummary(show, "Show"), productionStatus = ProductionStatus.RETURNING, seasons = seasons))
        repository.setFavorite(show, true)
        repository.setRating(show, 8)
        repository.setNote(show, "keep this")
        val before = db.collectionEntryQueries.selectById(show.toString()).executeAsOne()

        repository.remove(show)
        assertTrue(db.collectionEntryQueries.selectById(show.toString()).executeAsOne().deleted)
        repository.restore(show)

        val after = db.collectionEntryQueries.selectById(show.toString()).executeAsOne()
        assertFalse(after.deleted)
        assertTrue(after.isDirty, "a restore is a user action, so it syncs")
        assertTrue(after.favorite)
        assertEquals(8L, after.rating)
        assertEquals("keep this", after.note)
        assertEquals(before.addedAtEpochMs, after.addedAtEpochMs)
        assertEquals(before.airedEpisodes, after.airedEpisodes)
        assertEquals(before.totalEpisodes, after.totalEpisodes)
    }

    @Test
    fun restoring_a_title_that_is_not_removed_changes_nothing() = runTest {
        repository.upsertSnapshot(MediaDetails(MediaSummary(show, "Show"), productionStatus = ProductionStatus.RETURNING, seasons = seasons))
        val before = db.collectionEntryQueries.selectById(show.toString()).executeAsOne()

        repository.restore(show)

        assertEquals(before, db.collectionEntryQueries.selectById(show.toString()).executeAsOne())
    }

    /**
     * The conditional remove (#1213) deletes only the entry with the stamp the caller names. An entry removed and added
     * again since the stamp was read has a new stamp, so it survives; a second conditional remove finds nothing live.
     */
    @Test
    fun removeIfAddedAt_leaves_an_entry_re_added_since_the_stamp_was_read() = runTest {
        repository.upsertSnapshot(MediaDetails(MediaSummary(show, "Show"), productionStatus = ProductionStatus.RETURNING, seasons = seasons))
        val firstStamp = db.collectionEntryQueries.selectById(show.toString()).executeAsOne().addedAtEpochMs
        repository.remove(show)
        clock.advanceTo(clock.epochMs + 1_000)
        repository.upsertSnapshot(MediaDetails(MediaSummary(show, "Show"), productionStatus = ProductionStatus.RETURNING, seasons = seasons))
        val secondStamp = db.collectionEntryQueries.selectById(show.toString()).executeAsOne().addedAtEpochMs
        assertTrue(secondStamp != firstStamp, "the re-add gets a new stamp")

        assertFalse(repository.removeIfAddedAt(show, firstStamp, unlessWatchedSinceEpochMs = 0L), "the old stamp must not remove the re-added entry")
        assertFalse(db.collectionEntryQueries.selectById(show.toString()).executeAsOne().deleted)

        assertTrue(repository.removeIfAddedAt(show, secondStamp, unlessWatchedSinceEpochMs = 0L))
        assertTrue(db.collectionEntryQueries.selectById(show.toString()).executeAsOne().deleted)
        assertFalse(repository.removeIfAddedAt(show, secondStamp, unlessWatchedSinceEpochMs = 0L), "an entry already removed is not removed again")
    }

    /**
     * #1213 on the web driver: the JS worker answers an UPDATE with no rows, so SQLDelight reports 0 changed for a
     * statement that changed one. The answer must not depend on that count. [ZeroRowsForUpdate] runs every statement
     * and reports 0 for the guarded UPDATE, as that driver does.
     */
    @Test
    fun removeIfAddedAt_answers_true_when_the_driver_reports_no_rows_changed() = runTest {
        val zeroDb = MuvissDatabase(inMemoryDriver { ZeroRowsForUpdate(it) })
        val zeroRepository = SqlDelightCollectionRepository(zeroDb.collectionEntryQueries, RestoreTestDispatchers(UnconfinedTestDispatcher()), clock)
        zeroRepository.upsertSnapshot(MediaDetails(MediaSummary(show, "Show"), productionStatus = ProductionStatus.RETURNING, seasons = seasons))
        val stamp = zeroDb.collectionEntryQueries.selectById(show.toString()).executeAsOne().addedAtEpochMs

        assertFalse(zeroRepository.removeIfAddedAt(show, stamp + 1, unlessWatchedSinceEpochMs = 0L), "a stamp that is not the entry's removes nothing")
        assertFalse(zeroDb.collectionEntryQueries.selectById(show.toString()).executeAsOne().deleted)

        assertTrue(zeroRepository.removeIfAddedAt(show, stamp, unlessWatchedSinceEpochMs = 0L), "a live entry with its stamp is removed, whatever the driver reports")
        assertTrue(zeroDb.collectionEntryQueries.selectById(show.toString()).executeAsOne().deleted)
        assertFalse(zeroRepository.removeIfAddedAt(show, stamp, unlessWatchedSinceEpochMs = 0L), "an entry already removed is not removed again")
    }

    /**
     * The read sees the stamp, then the entry gets a new one before the remove (a remove and re-add in that gap). The
     * guarded UPDATE must match nothing, so the new entry survives. The return value still says `true`: it reports the
     * read, as documented on the repository method.
     */
    @Test
    fun removeIfAddedAt_leaves_an_entry_whose_stamp_changes_between_the_read_and_the_remove() = runTest {
        val id = show.toString()
        val hooked = MuvissDatabase(inMemoryDriver { StampChangesBeforeRemove(it, id) })
        val hookedRepository = SqlDelightCollectionRepository(hooked.collectionEntryQueries, RestoreTestDispatchers(UnconfinedTestDispatcher()), clock)
        hookedRepository.upsertSnapshot(MediaDetails(MediaSummary(show, "Show"), productionStatus = ProductionStatus.RETURNING, seasons = seasons))
        val stamp = hooked.collectionEntryQueries.selectById(id).executeAsOne().addedAtEpochMs

        assertTrue(hookedRepository.removeIfAddedAt(show, stamp, unlessWatchedSinceEpochMs = 0L))

        assertFalse(hooked.collectionEntryQueries.selectById(id).executeAsOne().deleted, "the remove changed a row whose stamp moved")
    }

    /**
     * The undo's remove is one guarded UPDATE with a read before it, and it opens no transaction. On the web driver a
     * cancellation while a transaction's END is awaited can leave later transactions looking nested (#1406), so a
     * removal that needs no transaction must not open one. The stamp guard in the UPDATE is what keeps a re-added
     * entry; the read only answers the Boolean.
     */
    @Test
    fun removeIfAddedAt_opens_no_transaction() = runTest {
        val counting = TransactionCounter(inMemoryDriver())
        val countingDb = MuvissDatabase(counting)
        val countingRepository = SqlDelightCollectionRepository(countingDb.collectionEntryQueries, RestoreTestDispatchers(UnconfinedTestDispatcher()), clock)
        countingRepository.upsertSnapshot(MediaDetails(MediaSummary(show, "Show"), productionStatus = ProductionStatus.RETURNING, seasons = seasons))
        val stamp = countingDb.collectionEntryQueries.selectById(show.toString()).executeAsOne().addedAtEpochMs
        val opened = counting.transactionsOpened

        assertTrue(countingRepository.removeIfAddedAt(show, stamp, unlessWatchedSinceEpochMs = 0L))

        assertEquals(0, counting.transactionsOpened - opened, "removeIfAddedAt opened a transaction")
    }
}

/**
 * Re-stamps the entry just before any soft delete of it, as a remove and re-add in the gap between the read and the
 * remove would. Only the statement the test names is affected.
 */
private class StampChangesBeforeRemove(private val delegate: SqlDriver, private val id: String) : SqlDriver by delegate {
    override fun execute(identifier: Int?, sql: String, parameters: Int, binders: (SqlPreparedStatement.() -> Unit)?): QueryResult<Long> {
        if (sql.trimStart().startsWith("UPDATE collectionEntry") && sql.contains("SET deleted = 1")) {
            delegate.execute(null, "UPDATE collectionEntry SET addedAtEpochMs = addedAtEpochMs + 1000 WHERE mediaId = '$id'", 0, null)
        }
        return delegate.execute(identifier, sql, parameters, binders)
    }
}

/** Counts the transactions a driver is asked to open. Statements pass through unchanged. */
private class TransactionCounter(private val delegate: SqlDriver) : SqlDriver by delegate {
    var transactionsOpened = 0
        private set

    override fun newTransaction(): QueryResult<Transacter.Transaction> {
        transactionsOpened++
        return delegate.newTransaction()
    }
}

/** Runs every statement, but reports no rows changed for an UPDATE on `collectionEntry`, as the web worker's answer does (#1213). */
private class ZeroRowsForUpdate(private val delegate: SqlDriver) : SqlDriver by delegate {
    override fun execute(identifier: Int?, sql: String, parameters: Int, binders: (SqlPreparedStatement.() -> Unit)?): QueryResult<Long> {
        val result = delegate.execute(identifier, sql, parameters, binders)
        return if (sql.trimStart().startsWith("UPDATE collectionEntry")) QueryResult.Value(0L) else result
    }
}

private class RestoreTestDispatchers(d: CoroutineDispatcher) : AppDispatchers {
    override val default = d
    override val io = d
}
