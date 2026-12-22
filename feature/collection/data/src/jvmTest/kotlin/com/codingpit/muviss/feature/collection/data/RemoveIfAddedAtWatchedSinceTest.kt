package com.codingpit.muviss.feature.collection.data

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.db.SqlPreparedStatement
import com.codingpit.muviss.core.common.AppDispatchers
import com.codingpit.muviss.core.database.MuvissDatabase
import com.codingpit.muviss.core.testing.FakeClock
import com.codingpit.muviss.core.testing.inMemoryDriver
import com.codingpit.muviss.models.Episode
import com.codingpit.muviss.models.EpisodeId
import com.codingpit.muviss.models.MediaDetails
import com.codingpit.muviss.models.MediaId
import com.codingpit.muviss.models.MediaSummary
import com.codingpit.muviss.models.ProductionStatus
import com.codingpit.muviss.models.Season
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The undo's remove keeps an entry the person watched since the verdict (#1252). The "watched since" check and the
 * conditional soft delete are one statement, so a viewing that lands between them is still seen.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RemoveIfAddedAtWatchedSinceTest {

    private val show = MediaId.tmdbTv("1399")
    private val seasons = listOf(Season(1, "S1", listOf(Episode(EpisodeId(show, 1, 1), 1, 1, "Pilot", airDateEpochDay = 100L))))

    /** The entry is added at [NOW_MS]. A viewing with [watchedAtMs] is written after the stamp is read and before the remove. */
    private class ViewingLandsBeforeRemove(private val delegate: SqlDriver, private val mediaId: String, private val watchedAtMs: Long) : SqlDriver by delegate {
        override fun execute(identifier: Int?, sql: String, parameters: Int, binders: (SqlPreparedStatement.() -> Unit)?): QueryResult<Long> {
            if (sql.trimStart().startsWith("UPDATE collectionEntry") && sql.contains("SET deleted = 1")) {
                delegate.execute(
                    null,
                    "INSERT INTO episodePlay (id, episodeId, mediaId, watchedAtEpochMs, updatedAtEpochMs, isDirty, deleted) " +
                        "VALUES ('play-1', 'tmdb:tv:1399/1/1', '$mediaId', $watchedAtMs, $watchedAtMs, 1, 0)",
                    0,
                    null,
                )
            }
            return delegate.execute(identifier, sql, parameters, binders)
        }
    }

    /** Adds the show, then undoes a verdict made at [DECIDED_AT_MS]; returns whether the entry is removed afterwards. */
    private suspend fun undoAfterViewingAt(watchedAtMs: Long): Boolean {
        val database = MuvissDatabase(inMemoryDriver { ViewingLandsBeforeRemove(it, show.toString(), watchedAtMs) })
        val repository = SqlDelightCollectionRepository(database.collectionEntryQueries, dispatchers(), FakeClock(NOW_MS))
        repository.upsertSnapshot(MediaDetails(MediaSummary(show, "Show"), productionStatus = ProductionStatus.RETURNING, seasons = seasons))
        assertTrue(database.collectionEntryQueries.selectById(show.toString()).executeAsOne().addedAtEpochMs == NOW_MS)
        repository.removeIfAddedAt(show, NOW_MS, unlessWatchedSinceEpochMs = DECIDED_AT_MS)
        return database.collectionEntryQueries.selectById(show.toString()).executeAsOne().deleted
    }

    @Test
    fun a_viewing_made_after_the_decision_keeps_the_entry_even_if_it_lands_after_the_read() = runTest {
        val deleted = undoAfterViewingAt(watchedAtMs = DECIDED_AT_MS + 1)

        assertFalse(deleted, "a viewing after the decision landed between the check and the remove, and the entry was removed")
    }

    @Test
    fun a_viewing_from_before_the_decision_does_not_keep_the_entry() = runTest {
        val deleted = undoAfterViewingAt(watchedAtMs = DECIDED_AT_MS - 1)

        assertTrue(deleted, "a viewing the verdict did not cause must not keep the entry it created")
    }

    private fun dispatchers(): AppDispatchers = object : AppDispatchers {
        private val dispatcher: CoroutineDispatcher = UnconfinedTestDispatcher()
        override val default: CoroutineDispatcher get() = dispatcher
        override val io: CoroutineDispatcher get() = dispatcher
    }

    private companion object {
        const val NOW_MS = 1_700_000_000_000L
        const val DECIDED_AT_MS = NOW_MS
    }
}
