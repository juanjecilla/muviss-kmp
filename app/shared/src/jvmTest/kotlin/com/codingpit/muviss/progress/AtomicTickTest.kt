package com.codingpit.muviss.progress

import com.codingpit.muviss.core.common.secrets.InMemorySecretStore
import com.codingpit.muviss.core.common.secrets.SecretStore
import com.codingpit.muviss.core.database.DatabaseDriverFactory
import com.codingpit.muviss.di.appModules
import com.codingpit.muviss.di.dropSharedSingletons
import com.codingpit.muviss.feature.collection.api.CollectionApi
import com.codingpit.muviss.feature.collection.api.CollectionSummary
import com.codingpit.muviss.feature.collection.api.LibraryState
import com.codingpit.muviss.feature.progress.api.Completion
import com.codingpit.muviss.feature.progress.api.CompletionKind
import com.codingpit.muviss.feature.progress.api.LibraryTick
import com.codingpit.muviss.feature.progress.api.LibraryTickResult
import com.codingpit.muviss.feature.progress.api.ProgressApi
import com.codingpit.muviss.models.Episode
import com.codingpit.muviss.models.EpisodeId
import com.codingpit.muviss.models.MediaDetails
import com.codingpit.muviss.models.MediaId
import com.codingpit.muviss.models.MediaSummary
import com.codingpit.muviss.models.ProductionStatus
import com.codingpit.muviss.models.Season
import com.codingpit.muviss.models.WatchStatus
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * A tick and the snapshot's aired count commit together or not at all (ADR 0037, #1115, #1125).
 *
 * The whole app graph over a real database file, so the production JVM driver (one connection per thread,
 * `BEGIN IMMEDIATE`) is the one under test. `runBlocking`, not `runTest`: the writes run on real dispatchers.
 */
class AtomicTickTest {

    private val show = MediaId.tmdbTv("1399")
    private lateinit var directory: File
    private lateinit var progress: ProgressApi
    private lateinit var collection: CollectionApi

    private fun episode(number: Int) = Episode(
        id = EpisodeId(show, 1, number),
        seasonNumber = 1,
        episodeNumber = number,
        name = "S1E$number",
        airDateEpochDay = number.toLong(),
    )

    private fun season(episodes: Int) = Season(1, "S1", (1..episodes).map(::episode))

    private fun details(episodes: Int) = MediaDetails(
        summary = MediaSummary(show, "Show"),
        productionStatus = ProductionStatus.RETURNING,
        seasons = listOf(season(episodes)),
    )

    @BeforeTest
    fun startGraph() {
        // Before anything is resolved: a cached singleton belongs to whichever graph resolved it first (#1130).
        dropSharedSingletons()
        directory = createTempDirectory("muviss-atomic-tick").toFile()
        val koin = startKoin {
            modules(
                appModules + module {
                    single { DatabaseDriverFactory(directory) }
                    single<SecretStore> { InMemorySecretStore() }
                },
            )
        }.koin
        progress = koin.get()
        collection = koin.get()
    }

    @AfterTest
    fun stopGraph() {
        // The directory stays: coroutines the graph started can still be reading the database after Koin stops, and a
        // vanished file surfaces as an uncaught exception in whichever test runs next.
        stopKoin()
    }

    private suspend fun entry(): CollectionSummary = withTimeout(TIMEOUT_MS) {
        collection.observeSummaries().first().single { it.mediaId == show }
    }

    /** Makes every viewing insert fail, from a second connection to the same file. */
    private fun breakViewingInserts() {
        val driver = DatabaseDriverFactory(directory).create()
        driver.execute(null, "CREATE TRIGGER fail_play BEFORE INSERT ON episodePlay BEGIN SELECT RAISE(ABORT, 'boom'); END", 0)
        driver.close()
    }

    @Test
    fun `a failed tick leaves the stale aired count untouched`() = runBlocking {
        // A snapshot of one episode, seen: caught up. Two more have aired since.
        collection.add(details(episodes = 1))
        progress.setEpisodeSeen(EpisodeId(show, 1, 1), true)
        assertEquals(WatchStatus.WATCHED, entry().status)
        breakViewingInserts()

        assertFails { progress.tickEpisode(EpisodeId(show, 1, 2), true, listOf(season(3))) }

        assertEquals(WatchStatus.WATCHED, entry().status, "the raise must roll back with the tick")
        assertEquals(1, entry().seenEpisodes)
    }

    @Test
    fun `a tick on a stale snapshot raises aired and still reports completion`() = runBlocking {
        collection.add(details(episodes = 1))
        progress.setEpisodeSeen(EpisodeId(show, 1, 1), true)
        val completion = async(start = CoroutineStart.UNDISPATCHED) { progress.completions.first() }

        // The second episode aired since the snapshot; ticking it catches the person up again.
        progress.tickEpisode(EpisodeId(show, 1, 2), true, listOf(season(2)))

        assertEquals(Completion(show, CompletionKind.CAUGHT_UP), withTimeout(TIMEOUT_MS) { completion.await() })
        assertEquals(2, entry().seenEpisodes)
        assertEquals(WatchStatus.WATCHED, entry().status)
    }

    /** A snapshot of one episode, seen, with [aired] episodes on screen now. */
    private suspend fun staleCaughtUp() {
        collection.add(details(episodes = 1))
        progress.setEpisodeSeen(EpisodeId(show, 1, 1), true)
    }

    private class Write(val name: String, val statusAfter: WatchStatus, val run: suspend () -> Unit)

    /** Every write that can mark something seen, handed a catalog of three aired episodes. */
    private val writes = listOf(
        Write("season mark", WatchStatus.WATCHED) { progress.markSeasonAiredSeen(season(3), TODAY) },
        Write("show mark", WatchStatus.WATCHED) { progress.markShowAiredSeen(listOf(season(3)), TODAY) },
        Write("catch-up to an episode", WatchStatus.WATCHING) { progress.markPreviousSeen(listOf(season(3)), EpisodeId(show, 1, 2)) },
        Write("caught up", WatchStatus.WATCHED) { progress.markAllAiredSeen(listOf(season(3)), TODAY) },
        Write("tick on screen", WatchStatus.WATCHING) { progress.tickEpisode(EpisodeId(show, 1, 2), true, listOf(season(3))) },
    )

    @Test
    fun `every bulk or on-screen write raises aired with it, and rolls back with it`() = runBlocking {
        writes.forEach { write ->
            restartWithTrigger(seed = ::staleCaughtUp)

            assertWriteFails(write.name) { write.run() }

            assertEquals(WatchStatus.WATCHED, entry().status, "${write.name} left a half write")
            assertEquals(1, entry().seenEpisodes, write.name)

            repairViewingInserts()
            withTimeout(TIMEOUT_MS) { write.run() }

            assertEquals(write.statusAfter, entry().status, write.name)

            // The read path floors aired at the seen count, so only taking a viewing back shows the stored count.
            progress.removeLatestPlay(EpisodeId(show, 1, 1))
            assertEquals(WatchStatus.WATCHING, entry().status, "${write.name} did not store the aired count")
        }
    }

    @Test
    fun `first plays raise from the ticked ids when no catalog is stored`() = runBlocking {
        staleCaughtUp()

        progress.recordFirstPlays(listOf(EpisodeId(show, 1, 2), EpisodeId(show, 1, 3)), watchedAtEpochMs = 1L)
        progress.removeLatestPlay(EpisodeId(show, 1, 3))

        assertEquals(2, entry().seenEpisodes)
        assertEquals(WatchStatus.WATCHING, entry().status, "three are known to have aired")
    }

    @Test
    fun `a rewatch raises to the rewatched episode`() = runBlocking {
        staleCaughtUp()

        progress.recordPlay(EpisodeId(show, 1, 2))
        progress.clearPlays(EpisodeId(show, 1, 2))

        assertEquals(WatchStatus.WATCHING, entry().status)
    }

    @Test
    fun `a special never raises the count`() = runBlocking {
        staleCaughtUp()

        progress.setEpisodeSeen(EpisodeId(show, 0, 1), true)

        assertEquals(WatchStatus.WATCHED, entry().status)
    }

    @Test
    fun `unticking never raises`() = runBlocking {
        staleCaughtUp()

        progress.tickEpisode(EpisodeId(show, 1, 1), false, listOf(season(3)))

        progress.setEpisodeSeen(EpisodeId(show, 1, 1), true)
        assertEquals(WatchStatus.WATCHED, entry().status)
    }

    @Test
    fun `ticking an episode already seen on a current snapshot completes nothing`() = runBlocking {
        staleCaughtUp()
        val seen = mutableListOf<Completion>()
        val collector = launch(start = CoroutineStart.UNDISPATCHED) { progress.completions.collect(seen::add) }

        progress.tickEpisode(EpisodeId(show, 1, 1), true, listOf(season(1)))
        yield()
        collector.cancel()

        assertEquals(emptyList(), seen)
    }

    private val addingTicks = listOf<LibraryTick>(
        LibraryTick.Single(EpisodeId(show, 1, 1)),
        LibraryTick.SeasonAired(season(2), TODAY),
        LibraryTick.ShowAired(listOf(season(2)), TODAY),
        LibraryTick.UpTo(listOf(season(2)), EpisodeId(show, 1, 2)),
        LibraryTick.Rewatch(EpisodeId(show, 1, 1)),
    )

    @Test
    fun `a failed tick on an unsaved title leaves it out of the library`() = runBlocking {
        addingTicks.forEach { tick ->
            restartWithTrigger()

            assertWriteFails("$tick") { progress.tickAddingToLibrary(show, details(episodes = 2), tick) }

            assertEquals(emptyList(), withTimeout(TIMEOUT_MS) { collection.observeSummaries().first() }, "$tick left an entry")
        }
    }

    @Test
    fun `a failed tick on a removed title leaves it removed`() = runBlocking {
        addingTicks.forEach { tick ->
            restartWithTrigger(seed = {
                collection.add(details(episodes = 2))
                collection.remove(show)
            })

            assertWriteFails("$tick") { progress.tickAddingToLibrary(show, details(episodes = 2), tick) }

            assertEquals(emptyList(), withTimeout(TIMEOUT_MS) { collection.observeSummaries().first() }, "$tick brought back the removed entry")
        }
    }

    @Test
    fun `ticking the last episode of an unsaved title adds it and reports completion`() = runBlocking {
        val completion = async(start = CoroutineStart.UNDISPATCHED) { progress.completions.first() }

        val result = progress.tickAddingToLibrary(show, details(episodes = 1), LibraryTick.Single(EpisodeId(show, 1, 1)))

        assertEquals(LibraryTickResult(addedEntry = true, written = listOf(EpisodeId(show, 1, 1))), result)
        assertEquals(Completion(show, CompletionKind.CAUGHT_UP), withTimeout(TIMEOUT_MS) { completion.await() })
        assertEquals(WatchStatus.WATCHED, entry().status)
    }

    @Test
    fun `an unsaved movie is added, watched and reported finished`() = runBlocking {
        val movie = MediaId.tmdbMovie("603")
        val film = MediaDetails(summary = MediaSummary(movie, "Film"), productionStatus = ProductionStatus.RELEASED, seasons = emptyList())
        val completion = async(start = CoroutineStart.UNDISPATCHED) { progress.completions.first() }

        val result = progress.tickAddingToLibrary(movie, film, LibraryTick.Movie)

        assertEquals(true, checkNotNull(result).addedEntry)
        assertEquals(Completion(movie, CompletionKind.FINISHED), withTimeout(TIMEOUT_MS) { completion.await() })
    }

    @Test
    fun `details of another title are refused and neither title is written`() = runBlocking {
        val other = MediaId.tmdbTv("2")
        val wrong = details(episodes = 2).copy(summary = MediaSummary(other, "Other show"))

        assertFails { progress.tickAddingToLibrary(show, wrong, LibraryTick.Single(EpisodeId(show, 1, 1))) }

        assertEquals(LibraryState.ABSENT, collection.presence(show).state)
        assertEquals(LibraryState.ABSENT, collection.presence(other).state)
    }

    @Test
    fun `a tick on a saved title adds nothing`() = runBlocking {
        collection.add(details(episodes = 2))

        val result = progress.tickAddingToLibrary(show, details(episodes = 2), LibraryTick.Single(EpisodeId(show, 1, 1)))

        assertEquals(false, checkNotNull(result).addedEntry)
        assertEquals(WatchStatus.WATCHING, entry().status)
    }

    @Test
    fun `a tick on a removed title restores the row and keeps what the library had`() = runBlocking {
        collection.add(details(episodes = 2))
        collection.setFavorite(show, true)
        collection.setRating(show, 8)
        val before = entry()
        collection.remove(show)

        // The screen's details carry a different title, as a fresher or differently-localised catalog might.
        val renamed = details(episodes = 2).copy(summary = MediaSummary(show, "Renamed show"))
        val result = progress.tickAddingToLibrary(show, renamed, LibraryTick.Single(EpisodeId(show, 1, 1)))

        assertEquals(true, checkNotNull(result).addedEntry, "a restore is an entry the tick put back, so undo may take it again")
        val after = entry()
        assertEquals("Show", after.title, "the removed row was rebuilt from the details on screen")
        assertEquals(before.addedAtEpochMs, after.addedAtEpochMs, "restoring must keep the original add stamp")
        assertTrue(after.favorite)
        assertEquals(8, after.rating)
        assertEquals(1, after.seenEpisodes)
    }

    @Test
    fun `undoing a restore removes the title again and keeps its user fields for the next restore`() = runBlocking {
        collection.add(details(episodes = 2))
        collection.setFavorite(show, true)
        collection.remove(show)
        progress.tickAddingToLibrary(show, null, LibraryTick.Single(EpisodeId(show, 1, 1)))

        collection.remove(show)

        assertEquals(emptyList(), withTimeout(TIMEOUT_MS) { collection.observeSummaries().first() })
        collection.restore(show)
        assertTrue(entry().favorite)
    }

    @Test
    fun `restoring a removed title and ticking its last unseen episode reports completion`() = runBlocking {
        collection.add(details(episodes = 2))
        progress.setEpisodeSeen(EpisodeId(show, 1, 1), true)
        collection.remove(show)
        val completion = async(start = CoroutineStart.UNDISPATCHED) { progress.completions.first() }

        progress.tickAddingToLibrary(show, null, LibraryTick.Single(EpisodeId(show, 1, 2)))

        assertEquals(Completion(show, CompletionKind.CAUGHT_UP), withTimeout(TIMEOUT_MS) { completion.await() })
        assertEquals(WatchStatus.WATCHED, entry().status)
    }

    @Test
    fun `a removed title with no details is restored from its row, not refused`() = runBlocking {
        collection.add(details(episodes = 2))
        collection.remove(show)

        val result = progress.tickAddingToLibrary(show, null, LibraryTick.Single(EpisodeId(show, 1, 1)))

        assertEquals(true, checkNotNull(result).addedEntry)
        assertEquals(1, entry().seenEpisodes)
    }

    /**
     * [block] must fail, within [TIMEOUT_MS], with the trigger's own error. A hang is a failure, not an expected throw:
     * the timeout is checked apart from the assertion, so it cannot pass as one. The cause chain must carry the
     * trigger's message, so a busy timeout or any other error cannot pass as the intended failure either.
     */
    private suspend fun assertWriteFails(name: String, block: suspend () -> Unit) {
        val failure: Throwable? = try {
            withTimeout(TIMEOUT_MS) { block() }
            null
        } catch (hang: TimeoutCancellationException) {
            throw AssertionError("$name hung instead of failing", hang)
        } catch (failed: Throwable) {
            failed
        }
        assertNotNull(failure, "$name did not fail")
        assertTrue(
            generateSequence(failure) { it.cause }.any { it.message?.contains("boom") == true },
            "$name failed, but not on the trigger: $failure",
        )
    }

    /** The timeout bounds the restart and the trigger's setup too, not just the write under test. */
    private suspend fun restartWithTrigger(seed: suspend () -> Unit = {}) = withTimeout(TIMEOUT_MS) {
        stopGraph()
        startGraph()
        seed()
        breakViewingInserts()
    }

    private fun repairViewingInserts() {
        val driver = DatabaseDriverFactory(directory).create()
        driver.execute(null, "DROP TRIGGER fail_play", 0)
        driver.close()
    }

    private companion object {
        const val TIMEOUT_MS = 5_000L
        const val TODAY = 100L
    }
}
