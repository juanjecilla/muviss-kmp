@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.codingpit.muviss.feature.collection.data

import app.cash.sqldelight.async.coroutines.awaitAsOne
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.db.SqlPreparedStatement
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
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * An outage refresh (#1781) racing a complete refresh of the same title must never lower the counts the complete one
 * raised. The complete refresh is injected at the seam: immediately before the outage refresh's own snapshot UPDATE
 * reaches SQLite, so any count the outage path read earlier is stale by then.
 */
class RefreshCountsRaceTest {

    private val show = MediaId.tmdbTv("1")
    private lateinit var driver: HookDriver
    private lateinit var database: MuvissDatabase
    private lateinit var repository: SqlDelightCollectionRepository
    private val clock = FakeClock(100L * 86_400_000L)

    @BeforeTest
    fun setUp() {
        driver = inMemoryDriver { HookDriver(it) }
        database = MuvissDatabase(driver)
        repository = SqlDelightCollectionRepository(database.collectionEntryQueries, ImmediateDispatchers(UnconfinedTestDispatcher()), clock)
    }

    @Test
    fun an_outage_refresh_without_the_season_cached_keeps_a_concurrent_raise() = runTest {
        repository.upsertSnapshot(details(season(1, 5), season(2, 5)))
        driver.beforeSnapshotWrite = { raiseCountsTo(12) }

        repository.refreshSnapshot(details(season(1, 5), unavailable = setOf(2)))

        assertTrue(driver.fired)
        assertCounts(aired = 12, total = 12)
    }

    @Test
    fun an_outage_refresh_with_the_season_cached_keeps_a_concurrent_higher_raise() = runTest {
        repository.upsertSnapshot(details(season(1, 5), season(2, 5)))
        store(season(2, 6))
        driver.beforeSnapshotWrite = { raiseCountsTo(12) }

        repository.refreshSnapshot(details(season(1, 5), unavailable = setOf(2)))

        assertTrue(driver.fired)
        assertCounts(aired = 12, total = 12)
    }

    @Test
    fun an_outage_refresh_with_the_season_cached_still_raises_past_the_stored_counts() = runTest {
        repository.upsertSnapshot(details(season(1, 5), season(2, 5)))
        store(season(2, 6))

        repository.refreshSnapshot(details(season(1, 5), unavailable = setOf(2)))

        assertCounts(aired = 11, total = 11)
    }

    @Test
    fun an_outage_refresh_floors_the_counts_at_the_regular_ticks() = runTest {
        repository.upsertSnapshot(details(season(1, 5), season(2, 5)))
        tick(season(1, 5))
        tick(season(2, 6))

        repository.refreshSnapshot(details(season(1, 5), unavailable = setOf(2)))

        assertCounts(aired = 11, total = 11)
    }

    @Test
    fun an_add_floors_the_counts_at_a_tick_that_lands_after_its_ticks_read() = runTest {
        driver.beforeInsert = { tickRaw(season(1, 3)) }

        repository.upsertSnapshot(details(season(1, 2)))

        assertTrue(driver.fired)
        assertCounts(aired = 3, total = 3)
    }

    private fun raiseCountsTo(count: Long) {
        driver.raw("UPDATE collectionEntry SET totalEpisodes = ?, airedEpisodes = ? WHERE mediaId = ?", 3) {
            bindLong(0, count)
            bindLong(1, count)
            bindString(2, show.toString())
        }
    }

    private fun tickRaw(season: Season) = season.episodes.forEach { episode ->
        driver.raw(
            "INSERT INTO episodeProgress(episodeId, mediaId, seasonNumber, episodeNumber, seen, updatedAtEpochMs, isDirty) VALUES (?, ?, ?, ?, 1, 1, 0)",
            5,
        ) {
            bindString(0, episode.id.toString())
            bindString(1, show.toString())
            bindLong(2, season.number.toLong())
            bindLong(3, episode.episodeNumber.toLong())
        }
    }

    /** The stored row, not [SqlDelightCollectionRepository.observeAll]: the read clamps the counts at the ticks. */
    private suspend fun assertCounts(aired: Long, total: Long) {
        val row = database.collectionEntryQueries.selectById(show.toString()).awaitAsOne()
        assertEquals(aired to total, row.airedEpisodes to row.totalEpisodes)
    }

    private fun details(vararg seasons: Season, unavailable: Set<Int> = emptySet()) = MediaDetails(
        MediaSummary(show, "Show"),
        productionStatus = ProductionStatus.RETURNING,
        seasons = seasons.toList(),
        unavailableSeasons = unavailable,
    )

    private fun season(number: Int, episodes: Int) = Season(
        number,
        "Season $number",
        (1..episodes).map { Episode(EpisodeId(show, number, it), number, it, "Episode $it", airDateEpochDay = 1L) },
    )

    private suspend fun store(season: Season) = season.episodes.forEach {
        database.episodeQueries.upsert(it.id.toString(), show.toString(), season.number.toLong(), season.name, it.episodeNumber.toLong(), it.name, it.airDateEpochDay, null, null, 0L)
    }

    private suspend fun tick(season: Season) = season.episodes.forEach {
        database.episodeProgressQueries.upsert(it.id.toString(), show.toString(), season.number.toLong(), it.episodeNumber.toLong(), true, 1L, false)
    }
}

/**
 * Runs a one-shot callback right before the repository's snapshot UPDATE ([beforeSnapshotWrite]) or its add's INSERT
 * ([beforeInsert]) reaches SQLite. The callback writes through [raw], on the wrapped driver, so it cannot trigger itself.
 */
private class HookDriver(private val delegate: SqlDriver) : SqlDriver by delegate {
    var beforeSnapshotWrite: (() -> Unit)? = null
    var beforeInsert: (() -> Unit)? = null
    var fired = false
        private set

    fun raw(sql: String, parameters: Int, binders: SqlPreparedStatement.() -> Unit) {
        delegate.execute(null, sql, parameters, binders)
    }

    override fun execute(identifier: Int?, sql: String, parameters: Int, binders: (SqlPreparedStatement.() -> Unit)?): QueryResult<Long> {
        val text = sql.trimStart()
        val hook = when {
            text.startsWith("UPDATE collectionEntry") && "SET title" in text -> beforeSnapshotWrite.also { beforeSnapshotWrite = null }
            text.startsWith("INSERT OR REPLACE INTO collectionEntry") -> beforeInsert.also { beforeInsert = null }
            else -> null
        }
        if (hook != null) {
            fired = true
            hook()
        }
        return delegate.execute(identifier, sql, parameters, binders)
    }
}
