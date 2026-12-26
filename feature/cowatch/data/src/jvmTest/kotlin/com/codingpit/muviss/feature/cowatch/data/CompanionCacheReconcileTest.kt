@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.codingpit.muviss.feature.cowatch.data

import app.cash.sqldelight.async.coroutines.awaitAsList
import com.codingpit.muviss.core.common.AppDispatchers
import com.codingpit.muviss.core.database.MuvissDatabase
import com.codingpit.muviss.core.sync.OAuthProvider
import com.codingpit.muviss.core.sync.ServerEntitlement
import com.codingpit.muviss.core.sync.SyncBackend
import com.codingpit.muviss.core.sync.SyncBackendId
import com.codingpit.muviss.core.sync.SyncChangeSet
import com.codingpit.muviss.core.sync.SyncCursor
import com.codingpit.muviss.core.sync.SyncPage
import com.codingpit.muviss.core.sync.SyncSession
import com.codingpit.muviss.core.sync.SyncTable
import com.codingpit.muviss.core.sync.companion.CompanionBackend
import com.codingpit.muviss.core.sync.companion.CompanionChangeSet
import com.codingpit.muviss.core.sync.companion.CompanionPage
import com.codingpit.muviss.core.sync.companion.CompanionPoolEntryChange
import com.codingpit.muviss.core.sync.companion.CompanionTable
import com.codingpit.muviss.core.testing.FakeClock
import com.codingpit.muviss.core.testing.inMemoryDatabase
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

private class ReconcileDispatchers(d: CoroutineDispatcher) : AppDispatchers {
    override val default = d
    override val io = d
}

/** A signed-in account whose grant is live, so the cycle reaches the pull. */
private class LiveGrantBackend : SyncBackend {
    override val id = SyncBackendId.SUPABASE
    override val session: Flow<SyncSession?> = MutableStateFlow(SyncSession(SyncBackendId.SUPABASE, "me", null, "access", null, null))
    override suspend fun syncGrantedUntil(): Long? = 10_000L
    override suspend fun refreshSession(): Result<SyncSession> = error("not used")
    override suspend fun signInAnonymously(): Result<SyncSession> = error("not used")
    override suspend fun beginOAuth(provider: OAuthProvider, redirectUri: String): Result<String> = error("not used")
    override suspend fun completeOAuth(authCode: String): Result<SyncSession> = error("not used")
    override suspend fun signOut() = Unit
    override suspend fun push(changes: SyncChangeSet): Result<Unit> = error("not used")
    override suspend fun pull(after: Map<SyncTable, SyncCursor>, onPage: suspend (SyncPage) -> Unit): Result<Unit> = error("not used")
    override suspend fun fetchEntitlement(): Result<ServerEntitlement?> = error("not used")
    override suspend fun deleteAccount(accountId: String): Result<Unit> = error("not used")
}

/** The co-watch transport: [pages] are what the server returns for the pull, or [failure] if it fails. */
private class ReconcileCompanionBackend(
    var pages: List<CompanionPoolEntryChange> = emptyList(),
    var failure: Throwable? = null,
) : CompanionBackend {
    override suspend fun push(changes: CompanionChangeSet): Result<Unit> = Result.success(Unit)

    override suspend fun pull(
        after: Map<CompanionTable, SyncCursor>,
        onPage: suspend (CompanionPage) -> Unit,
    ): Result<Unit> {
        failure?.let { return Result.failure(it) }
        if (pages.isNotEmpty()) {
            onPage(CompanionPage(CompanionTable.POOL_ENTRY, CompanionChangeSet(poolEntries = pages), SyncCursor(1L)))
        }
        return Result.success(Unit)
    }
}

/**
 * #1341: a companion's cached pool rows are removed by a pulled tombstone only. Deleting that account cascades its
 * rows server-side with no tombstone, so an incremental pull never mentions them. Only a complete pull can show
 * which cached copies are gone.
 */
class CompanionCacheReconcileTest {

    private lateinit var database: MuvissDatabase
    private val clock = FakeClock(1_000L)

    @BeforeTest
    fun setUp() {
        database = inMemoryDatabase()
    }

    private suspend fun cache(companion: String, mediaId: String) = database.companionPoolQueries.upsertIn(
        companionUserId = companion,
        mediaId = mediaId,
        mediaType = "MOVIE",
        title = "cached",
        posterUrl = null,
        genres = "",
        runtimeMinutes = null,
        started = false,
        seen = false,
        pinned = false,
        publishedAtEpochMs = 100L,
        flatrateProviderIds = "",
    )

    private fun syncer(companion: CompanionBackend) = CompanionSyncer(
        database = database,
        backend = LiveGrantBackend(),
        companionBackend = companion,
        dispatchers = ReconcileDispatchers(UnconfinedTestDispatcher()),
        clock = clock,
    )

    private suspend fun cachedKeys(): List<Pair<String, String>> = database.companionPoolQueries.selectAllIn().awaitAsList().map { it.companionUserId to it.mediaId }

    private fun liveRowFrom(companion: String, mediaId: String) = CompanionPoolEntryChange(
        userId = companion,
        recipientId = "me",
        mediaId = mediaId,
        mediaType = "MOVIE",
        title = "live",
        posterUrl = null,
        genres = "",
        runtimeMinutes = null,
        started = false,
        seen = false,
        pinned = false,
        updatedAtEpochMs = 300L,
        deleted = false,
    )

    @Test
    fun `a complete pull drops cached copies the server no longer returns, including a deleted companion's`() = runTest {
        cache("friend", "movie-1")
        cache("friend", "movie-2")
        cache("deleted-account", "movie-3")
        val backend = ReconcileCompanionBackend(pages = listOf(liveRowFrom("friend", "movie-1")))

        syncer(backend).syncNow(fullPull = true).getOrThrow()

        assertEquals(listOf("friend" to "movie-1"), cachedKeys())
    }

    @Test
    fun `an incremental pull leaves cached copies alone, because it cannot see what was removed`() = runTest {
        cache("friend", "movie-1")
        cache("deleted-account", "movie-3")
        val backend = ReconcileCompanionBackend(pages = emptyList())

        syncer(backend).syncNow().getOrThrow()

        assertEquals(2, cachedKeys().size)
    }

    @Test
    fun `a complete pull that fails drops nothing`() = runTest {
        cache("friend", "movie-1")
        val backend = ReconcileCompanionBackend(failure = IllegalStateException("offline"))

        syncer(backend).syncNow(fullPull = true)

        assertEquals(listOf("friend" to "movie-1"), cachedKeys())
    }
}
