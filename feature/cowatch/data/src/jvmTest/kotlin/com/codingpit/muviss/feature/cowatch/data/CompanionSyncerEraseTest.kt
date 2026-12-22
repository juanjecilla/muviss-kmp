@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.codingpit.muviss.feature.cowatch.data

import app.cash.sqldelight.async.coroutines.awaitAsList
import com.codingpit.muviss.core.database.MuvissDatabase
import com.codingpit.muviss.core.sync.SyncCursor
import com.codingpit.muviss.core.sync.SyncIdleLock
import com.codingpit.muviss.core.sync.companion.CompanionBackend
import com.codingpit.muviss.core.sync.companion.CompanionChangeSet
import com.codingpit.muviss.core.sync.companion.CompanionPage
import com.codingpit.muviss.core.sync.companion.CompanionPoolEntryChange
import com.codingpit.muviss.core.sync.companion.CompanionPullReport
import com.codingpit.muviss.core.sync.companion.CompanionTable
import com.codingpit.muviss.core.testing.FakeClock
import com.codingpit.muviss.core.testing.inMemoryDatabase
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertTrue

/** A pull that has started and is held until [release]; it then applies one pool row addressed to this account. */
private class HeldPullBackend(
    private val started: CompletableDeferred<Unit>,
    private val release: CompletableDeferred<Unit>,
) : CompanionBackend {
    override suspend fun push(changes: CompanionChangeSet): Result<Unit> = Result.success(Unit)

    override suspend fun pull(
        after: Map<CompanionTable, SyncCursor>,
        onPage: suspend (CompanionPage) -> Unit,
    ): Result<CompanionPullReport> {
        started.complete(Unit)
        release.await()
        onPage(
            CompanionPage(
                table = CompanionTable.POOL_ENTRY,
                changes = CompanionChangeSet(
                    poolEntries = listOf(
                        CompanionPoolEntryChange(
                            userId = "friend",
                            recipientId = "me",
                            mediaId = "movie-1",
                            mediaType = "MOVIE",
                            title = "A title the friend published",
                            posterUrl = null,
                            genres = "",
                            runtimeMinutes = null,
                            started = false,
                            seen = false,
                            pinned = false,
                            updatedAtEpochMs = 700L,
                            deleted = false,
                        ),
                    ),
                ),
                cursor = SyncCursor(1L),
            ),
        )
        return Result.success(LIVE_PULL)
    }
}

/** The app's idle lock is SyncEngine's mutex; a plain one has the same "nothing in flight while held" meaning here. */
private class MutexIdleLock : SyncIdleLock {
    private val mutex = Mutex()

    override suspend fun runIdle(block: suspend () -> Unit) = mutex.withLock { block() }
}

/**
 * #1237: Delete all data and account deletion run inside [SyncIdleLock.runIdle]. A companion pull already in flight
 * must not apply its rows after the erase, or co-watch data from the erased account survives it.
 */
class CompanionSyncerEraseTest {

    private lateinit var database: MuvissDatabase
    private val clock = FakeClock(1_000L)

    @BeforeTest
    fun setUp() = runTest {
        database = inMemoryDatabase()
        database.libraryOwnedBy("me")
    }

    @Test
    fun `a companion pull held across an erase leaves no companion rows behind`() = runTest {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val idle = MutexIdleLock()
        val dispatchers = GateDispatchers(StandardTestDispatcher(testScheduler))
        val syncer = CompanionSyncer(
            database = database,
            backend = GateSyncBackend(grantedUntil = 10_000L),
            companionBackend = HeldPullBackend(started, release),
            dispatchers = dispatchers,
            clock = clock,
            syncIdle = idle,
        )

        val cycle = async { syncer.syncNow() }
        started.await()

        // The erase, as SqlDelightLocalDataEraser runs it: under the idle lock, deleting the co-watch copies.
        val erase = launch {
            idle.runIdle {
                database.companionPoolQueries.deleteAllIn()
                database.companionLinkQueries.deleteAll()
            }
        }
        // Let the erase reach the lock while the pull is still held.
        runCurrent()
        release.complete(Unit)
        cycle.await()
        erase.join()

        assertTrue(database.companionPoolQueries.selectInForCompanion("friend").awaitAsList().isEmpty(), "a pulled row survived the erase")
    }
}
