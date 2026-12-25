package com.codingpit.muviss.feature.triage.data

import app.cash.sqldelight.db.SqlDriver
import com.codingpit.muviss.core.common.widget.NoOpWidgetRefresher
import com.codingpit.muviss.core.database.MuvissDatabase
import com.codingpit.muviss.core.testing.FakeClock
import com.codingpit.muviss.core.testing.inMemoryDriver
import com.codingpit.muviss.feature.collection.data.SqlDelightCollectionRepository
import com.codingpit.muviss.feature.progress.api.ProgressApi
import com.codingpit.muviss.feature.progress.data.SqlDelightProgressRepository
import com.codingpit.muviss.feature.triage.api.TriageVerdict
import com.codingpit.muviss.feature.triage.domain.RecordDecisionUseCase
import com.codingpit.muviss.feature.triage.domain.UndoDecisionUseCase
import com.codingpit.muviss.models.EpisodeId
import com.codingpit.muviss.models.MediaId
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.concurrent.Executors
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * A verdict's add, claim and ticks commit together or not at all (ADR 0010, #1076, #1154). Each write is made to fail in
 * turn by a trigger on the real database, so the rollback under test is SQLite's, not a fake's. The dispatcher is one
 * instance for every repository: a second one would redispatch inside the transaction and split it across connections.
 */
class RecordDecisionAtomicityTest {

    private lateinit var driver: SqlDriver
    private lateinit var database: MuvissDatabase
    private lateinit var record: RecordDecisionUseCase
    private lateinit var undo: UndoDecisionUseCase
    private lateinit var triageRepository: SqlDelightTriageDecisionRepository
    private lateinit var collectionApi: RealCollectionApi
    private lateinit var progressApi: RealProgressApi
    private lateinit var clock: FakeClock
    private lateinit var details: CountingDetailsSource
    private lateinit var pinned: ExecutorCoroutineDispatcher

    private val ended = showDetails(id = "1396", airedCount = 3, productionStatus = com.codingpit.muviss.models.ProductionStatus.ENDED)

    /** Closed after each test, so no thread outlives the database it served. */
    @AfterTest
    fun tearDown() {
        pinned.close()
    }

    @BeforeTest
    fun setUp() {
        driver = inMemoryDriver()
        database = MuvissDatabase(driver)
        // One thread for every database call and for the verdict's coroutine. SQLDelight keeps the open transaction per
        // thread, so a cancellation that resumes on another thread can leave the transaction open (#1406). Pinning keeps
        // this test on the rollback #1184 claims; the transaction seam itself now pins its body (see #1406).
        pinned = Executors.newSingleThreadExecutor { runnable -> Thread(runnable, "triage-atomicity-db") }.asCoroutineDispatcher()
        val dispatchers = ImmediateDispatchers(pinned)
        clock = FakeClock(NOW_EPOCH_MS)
        val progressRepository = SqlDelightProgressRepository(database.episodeProgressQueries, database.episodePlayQueries, dispatchers, clock, NoOpWidgetRefresher)
        progressApi = RealProgressApi(progressRepository)
        collectionApi = RealCollectionApi(SqlDelightCollectionRepository(database.collectionEntryQueries, dispatchers, clock))
        triageRepository = SqlDelightTriageDecisionRepository(database.triageDecisionQueries, dispatchers, clock)
        details = CountingDetailsSource(mapOf(ended.id to ended))
        record = RecordDecisionUseCase(triageRepository, collectionApi, progressApi, details, clock)
        undo = UndoDecisionUseCase(triageRepository, collectionApi, progressApi)
    }

    /** Makes every write matching [trigger] fail with `boom`, from the same database. */
    private fun failOn(name: String, table: String, condition: String = "") {
        driver.execute(null, "CREATE TRIGGER $name BEFORE INSERT ON $table $condition BEGIN SELECT RAISE(ABORT, 'boom'); END", 0)
    }

    private fun repair(name: String) {
        driver.execute(null, "DROP TRIGGER $name", 0)
    }

    /** Runs [block], which must fail within the timeout with the trigger's own error, never a hang or another cause. */
    private fun assertFailsWithBoom(name: String, block: suspend () -> Unit) = runBlocking {
        val failure: Throwable? = try {
            withTimeout(TIMEOUT_MS) { block() }
            null
        } catch (hang: TimeoutCancellationException) {
            fail("$name hung instead of failing: $hang")
        } catch (e: Throwable) {
            e
        }
        assertTrue(failure != null, "$name did not fail")
        val mentionsBoom = generateSequence(failure) { it.cause }.any { it.message?.contains("boom") == true }
        assertTrue(mentionsBoom, "$name failed, but not with the trigger's error: $failure")
    }

    private suspend fun assertNothingWritten(name: String) {
        assertEquals(emptyList(), collectionApi.observeSummaries().first(), "$name left an entry")
        assertEquals(0, database.episodePlayQueries.selectAll().executeAsList().size, "$name left a viewing")
        assertEquals(0, database.episodeProgressQueries.selectAll().executeAsList().size, "$name left a tick")
        val decision = triageRepository.observeDecision(ended.id).first()
        assertTrue(decision != null, "the decision is recorded before the transaction, so it survives")
        assertFalse(decision.resolved, "$name left the decision resolved")
        assertFalse(decision.createdEntry, "$name left a claim that names no entry")
        assertEquals(null, decision.entryAddedAtEpochMs, "$name left a stamp for an entry that is not there")
        assertEquals(emptyList(), decision.tickedPlayIds, "$name left viewing ids that name nothing")
    }

    @Test
    fun a_failed_claim_write_leaves_no_entry_no_viewing_and_an_unresolved_decision() = runBlocking {
        failOn("fail_claim", "triageDecision", "WHEN NEW.createdEntry = 1")

        assertFailsWithBoom("the claim write") { record(ended.summary, TriageVerdict.CAUGHT_UP).getOrThrow() }

        assertNothingWritten("the claim write")
    }

    @Test
    fun a_failed_viewing_write_leaves_no_entry_and_no_claim() = runBlocking {
        failOn("fail_play", "episodePlay")

        assertFailsWithBoom("a viewing write") { record(ended.summary, TriageVerdict.CAUGHT_UP).getOrThrow() }

        assertNothingWritten("a viewing write")
    }

    /** The first viewing is written and the next one fails: the one already written goes too, with the entry and claim. */
    @Test
    fun a_failed_later_viewing_write_takes_back_the_viewings_already_written() = runBlocking {
        failOn("fail_later_play", "episodePlay", "WHEN (SELECT COUNT(*) FROM episodePlay) >= 1")

        assertFailsWithBoom("a later viewing write") { record(ended.summary, TriageVerdict.CAUGHT_UP).getOrThrow() }

        assertNothingWritten("a later viewing write")
    }

    @Test
    fun a_retry_after_a_failed_claim_write_claims_once_and_undo_removes_the_entry() = runBlocking {
        failOn("fail_claim", "triageDecision", "WHEN NEW.createdEntry = 1")
        assertFailsWithBoom("the claim write") { record(ended.summary, TriageVerdict.CAUGHT_UP).getOrThrow() }
        repair("fail_claim")

        record.retry(triageRepository.observeDecision(ended.id).first()!!).getOrThrow()

        val claim = triageRepository.observeDecision(ended.id).first()!!
        assertTrue(claim.createdEntry && claim.resolved)
        assertEquals(1, collectionApi.observeSummaries().first().size)

        undo(ended.id, TriageVerdict.CAUGHT_UP)

        assertEquals(emptyList(), collectionApi.observeSummaries().first())
    }

    @Test
    fun a_retry_after_a_failed_viewing_write_writes_every_viewing_and_the_claim() = runBlocking {
        failOn("fail_play", "episodePlay")
        assertFailsWithBoom("a viewing write") { record(ended.summary, TriageVerdict.CAUGHT_UP).getOrThrow() }
        repair("fail_play")

        record.retry(triageRepository.observeDecision(ended.id).first()!!).getOrThrow()

        assertEquals(3, database.episodePlayQueries.selectAll().executeAsList().size)
        assertTrue(triageRepository.observeDecision(ended.id).first()!!.createdEntry)
    }

    /**
     * #1184: a cancellation that lands inside the verdict's transaction, after the entry and the claim are written, rolls
     * the whole verdict back. The suspension follows the viewing writes, the last thing before the transaction commits.
     *
     * Runs on the pinned thread (see [setUp]). The thread-migration case, where a cancelled body resumes elsewhere and
     * the rollback is lost, is covered by `InTransactionThreadTest` in `:feature:progress:data` (#1406).
     */
    @Test
    fun a_cancellation_inside_the_transaction_rolls_back_the_entry_claim_and_viewings() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val gated = RecordDecisionUseCase(triageRepository, collectionApi, GatedProgressApi(progressApi, entered), details, clock)

        val job = launch(pinned) { gated(ended.summary, TriageVerdict.CAUGHT_UP) }
        withTimeout(TIMEOUT_MS) { entered.await() }
        job.cancelAndJoin()

        assertNothingWritten("a cancellation inside the transaction")
    }

    /**
     * Writes the verdict's viewings through the real repository, then parks until the caller is cancelled, so the
     * rollback has viewings and ticks to undo as well as the entry and claim.
     */
    private class GatedProgressApi(private val delegate: ProgressApi, private val entered: CompletableDeferred<Unit>) : ProgressApi by delegate {
        override suspend fun recordFirstPlays(episodeIds: List<EpisodeId>, watchedAtEpochMs: Long) {
            delegate.recordFirstPlays(episodeIds, watchedAtEpochMs)
            entered.complete(Unit)
            awaitCancellation()
        }
    }

    private companion object {
        const val TIMEOUT_MS = 10_000L
    }
}
