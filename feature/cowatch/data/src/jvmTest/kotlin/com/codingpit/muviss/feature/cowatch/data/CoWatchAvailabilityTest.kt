@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.codingpit.muviss.feature.cowatch.data

import app.cash.sqldelight.async.coroutines.awaitAsList
import com.codingpit.muviss.core.common.erase.DataEraseFence
import com.codingpit.muviss.core.testing.FakeClock
import com.codingpit.muviss.core.testing.inMemoryDatabase
import com.codingpit.muviss.feature.collection.api.CollectionApi
import com.codingpit.muviss.feature.collection.api.CollectionSummary
import com.codingpit.muviss.feature.cowatch.api.CoWatchAvailability
import com.codingpit.muviss.feature.cowatch.api.CoWatchUnavailableException
import com.codingpit.muviss.feature.cowatch.api.PoolSource
import com.codingpit.muviss.feature.cowatch.domain.AcceptInviteUseCase
import com.codingpit.muviss.feature.cowatch.domain.CreateInviteUseCase
import com.codingpit.muviss.feature.cowatch.domain.InviteCode
import com.codingpit.muviss.feature.cowatch.domain.PoolItem
import com.codingpit.muviss.feature.cowatch.domain.PublishWatchPoolUseCase
import com.codingpit.muviss.feature.cowatch.domain.WatchProviderRefresher
import com.codingpit.muviss.feature.cowatch.domain.WatchProviderSource
import com.codingpit.muviss.models.MediaId
import com.codingpit.muviss.models.MediaType
import com.codingpit.muviss.models.WatchStatus
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import java.lang.reflect.Proxy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val NONCE = "0123456789abcdef"
private const val FRIEND = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
private const val OTHER = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"

/** Co-watch reads and writes are for the signed-in account that owns the library. The session here is "me". */
class CoWatchAvailabilityTest {

    private val database = inMemoryDatabase()
    private val session = GateSyncBackend(grantedUntil = 10_000L)
    private val dispatchers = GateDispatchers(UnconfinedTestDispatcher())
    private val clock = FakeClock(5_000L)
    private val repository = SqlDelightCoWatchRepository(database, session, clock, dispatchers)

    private fun signOut() {
        session.current.value = null
    }

    private suspend fun seedRows() {
        database.companionLinkQueries.upsert(FRIEND, null, "nonce", "ACCEPTED", "ACCEPTED", 1L, 100L, false, false)
        database.companionPoolQueries.upsertOut(FRIEND, "tmdb:movie:1", "movie", "Ours", null, "", null, false, false, false, 100L, false, false, "")
        database.companionPoolQueries.upsertIn(FRIEND, "tmdb:movie:2", "movie", "Theirs", null, "", null, false, false, false, 100L, "")
    }

    private suspend fun rows() = listOf(
        database.companionLinkQueries.selectAll().awaitAsList(),
        database.companionPoolQueries.selectOutForCompanion(FRIEND).awaitAsList(),
        database.companionPoolQueries.selectAllIn().awaitAsList(),
    )

    private fun item(id: String) = PoolItem(MediaId.tmdbMovie(id), MediaType.MOVIE, "Title $id", null, emptyList(), 100, started = false, seen = false, pinned = false)

    private suspend fun assertUnavailable(expected: CoWatchAvailability) {
        seedRows()
        val before = rows()

        assertEquals(expected, repository.observeAvailability().first())
        assertNull(repository.availableAccount())
        assertIs<CoWatchUnavailableException>(CreateInviteUseCase(repository) { NONCE }().exceptionOrNull())
        assertIs<CoWatchUnavailableException>(AcceptInviteUseCase(repository)("$OTHER.$NONCE").exceptionOrNull())
        assertIs<CoWatchUnavailableException>(repository.acceptInvite("me", InviteCode(OTHER, NONCE)).exceptionOrNull())
        assertIs<CoWatchUnavailableException>(repository.confirmCompanion(FRIEND).exceptionOrNull())
        repository.setLocalName(FRIEND, "Name")
        repository.unlink(FRIEND)
        repository.publishPool("me", listOf(item("3")))

        assertEquals(before, rows(), "every row is as it was")
        assertEquals(emptyList(), repository.observeCompanions().first())
        assertEquals(emptyList(), repository.observeCompanionPool(FRIEND).first())
    }

    @Test
    fun `unavailable while an account choice is pending`() = runTest {
        database.libraryOwnedBy("previous")
        assertUnavailable(CoWatchAvailability.ACCOUNT_CHOICE_PENDING)

        val settings = repository.observePoolSettings().first()
        repository.setPoolSource(PoolSource.Named("list"))
        repository.setIncludeSeenByDefault(!settings.includeSeenByDefault)
        assertEquals(settings, repository.observePoolSettings().first())
    }

    @Test
    fun `unavailable before the library has an owner`() = runTest {
        assertUnavailable(CoWatchAvailability.NOT_READY)
    }

    @Test
    fun `unavailable while signed out`() = runTest {
        database.libraryOwnedBy("me")
        signOut()
        assertUnavailable(CoWatchAvailability.NOT_READY)
    }

    @Test
    fun `available to the owner`() = runTest {
        database.libraryOwnedBy("me")
        seedRows()

        assertEquals(CoWatchAvailability.AVAILABLE, repository.observeAvailability().first())
        assertTrue(CreateInviteUseCase(repository) { NONCE }().isSuccess)
        AcceptInviteUseCase(repository)("$OTHER.$NONCE").getOrThrow()
        repository.confirmCompanion(FRIEND).getOrThrow()
        repository.setLocalName(FRIEND, "Name")
        repository.publishPool("me", listOf(item("3")))

        assertEquals(mapOf(FRIEND to "Name", OTHER to null), repository.observeCompanions().first().associate { it.userId to it.localName })
        assertEquals(1, repository.observeCompanionPool(FRIEND).first().size)
        assertEquals(listOf("tmdb:movie:3"), database.companionPoolQueries.selectOutForCompanion(FRIEND).awaitAsList().map { it.mediaId })
        repository.unlink(FRIEND)
        assertEquals(emptyList(), repository.observeCompanionPool(FRIEND).first())
    }

    /** #1742: they do not publish an unchanged title again, so what is stored is all a new link has to show. */
    @Test
    fun `linking again shows what an unlinked companion had shared`() = runTest {
        database.libraryOwnedBy("me")
        seedRows()
        val shared = repository.observeCompanionPool(FRIEND).first()
        assertEquals(listOf("Theirs"), shared.map { it.title })

        repository.unlink(FRIEND)
        assertEquals(emptyList(), repository.observeCompanionPool(FRIEND).first())

        AcceptInviteUseCase(repository)("$FRIEND.$NONCE").getOrThrow()
        assertEquals(shared, repository.observeCompanionPool(FRIEND).first())
    }

    @Test
    fun `titles are shown only while both sides are linked`() = runTest {
        database.libraryOwnedBy("me")
        seedRows()
        val links = database.companionLinkQueries

        links.upsert(FRIEND, null, "nonce", "INVITED", "ACCEPTED", 1L, 100L, false, false)
        assertEquals(emptyList(), repository.observeCompanionPool(FRIEND).first(), "not confirmed here")
        links.upsert(FRIEND, null, "nonce", "ACCEPTED", "REVOKED", 1L, 100L, false, false)
        assertEquals(emptyList(), repository.observeCompanionPool(FRIEND).first(), "they unlinked")
        links.delete(FRIEND)
        assertEquals(emptyList(), repository.observeCompanionPool(FRIEND).first(), "no link at all")
    }

    @Test
    fun `a pool is published only for the account it was built for`() = runTest {
        database.libraryOwnedBy("me")
        seedRows()
        val before = rows()

        repository.publishPool("someone else", listOf(item("3")))

        assertEquals(before, rows())
    }

    @Test
    fun `publishing waits on nothing while co-watch is unavailable`() = runTest {
        database.libraryOwnedBy("previous")
        // Neither api is resolved, and no provider is asked for.
        publish(collection = { error("not read") }) { error("not asked") }()
    }

    @Test
    fun `a pool built before the library changed hands is not published`() = runTest {
        database.libraryOwnedBy("me")
        seedRows()
        val before = rows()
        var asked = 0

        publish(collection = { libraryOf("603") }) {
            asked++
            session.current.value = session.current.value?.copy(userId = "next")
            database.syncStateQueries.setOwner("next")
        }()

        assertEquals(1, asked)
        assertEquals(before, rows())
    }

    /** Only what a pool is built from: one title not started yet. */
    private fun libraryOf(id: String): CollectionApi {
        val summaries = flowOf(listOf(CollectionSummary(MediaId.tmdbMovie(id), "Title", null, WatchStatus.NOT_STARTED)))
        return Proxy.newProxyInstance(CollectionApi::class.java.classLoader, arrayOf(CollectionApi::class.java)) { _, method, _ ->
            if (method.name == "observeSummaries") summaries else error("${method.name} is not used here")
        } as CollectionApi
    }

    private fun publish(collection: () -> CollectionApi, onProviders: suspend () -> Unit): PublishWatchPoolUseCase {
        val source = object : WatchProviderSource {
            override val region = "ES"

            override suspend fun fetchFlatrateIds(mediaId: MediaId, region: String): Result<Set<String>> {
                onProviders()
                return Result.success(emptySet())
            }
        }
        val refresher = WatchProviderRefresher(SqlDelightWatchProviderCache(database, clock, dispatchers), source, clock, erasures = DataEraseFence())
        return PublishWatchPoolUseCase(collection, { error("no list is read") }, repository, refresher)
    }
}
