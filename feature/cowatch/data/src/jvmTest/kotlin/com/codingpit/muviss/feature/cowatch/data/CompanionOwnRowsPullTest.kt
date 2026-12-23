@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.codingpit.muviss.feature.cowatch.data

import app.cash.sqldelight.async.coroutines.awaitAsList
import app.cash.sqldelight.async.coroutines.awaitAsOne
import app.cash.sqldelight.async.coroutines.awaitAsOneOrNull
import com.codingpit.muviss.core.database.MuvissDatabase
import com.codingpit.muviss.core.sync.SyncCursor
import com.codingpit.muviss.core.sync.companion.CompanionChangeSet
import com.codingpit.muviss.core.sync.companion.CompanionLinkChange
import com.codingpit.muviss.core.sync.companion.CompanionPage
import com.codingpit.muviss.core.sync.companion.CompanionPoolEntryChange
import com.codingpit.muviss.core.sync.companion.CompanionTable
import com.codingpit.muviss.core.testing.FakeClock
import com.codingpit.muviss.core.testing.inMemoryDatabase
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * #1823: the server keeps the newer of two writes and answers the older one `200`, so a device whose
 * clock runs slow believes its edit landed. The row the server kept comes back on the next pull, as an
 * own row (`user_id == me`), and has to win here — otherwise the two devices never converge.
 */
class CompanionOwnRowsPullTest {

    private lateinit var database: MuvissDatabase
    private val clock = FakeClock(1_000L)

    @BeforeTest
    fun setUp() {
        database = inMemoryDatabase()
    }

    private suspend fun pull(links: List<CompanionLinkChange> = emptyList(), pool: List<CompanionPoolEntryChange> = emptyList()) {
        val companion = ScriptedCompanionBackend(
            pages = listOf(
                CompanionPage(CompanionTable.entries.first(), CompanionChangeSet(links = links, poolEntries = pool), SyncCursor(1)),
            ),
        )
        val syncer = CompanionSyncer(
            database = database,
            backend = GateSyncBackend(grantedUntil = 10_000L),
            companionBackend = companion,
            dispatchers = GateDispatchers(UnconfinedTestDispatcher()),
            clock = clock,
        )
        syncer.syncNow().getOrThrow()
    }

    private suspend fun localLink(state: String, updatedAt: Long) {
        database.companionLinkQueries.upsert(
            companionUserId = "friend",
            localName = "Sam",
            nonce = "nonce",
            state = state,
            remoteState = null,
            createdAtEpochMs = 100L,
            updatedAtEpochMs = updatedAt,
            isDirty = false,
            deleted = false,
        )
    }

    private fun serverLink(state: String, updatedAt: Long, deleted: Boolean = false) = CompanionLinkChange(
        userId = "me",
        recipientId = "friend",
        state = state,
        nonce = "nonce",
        createdAtEpochMs = 100L,
        updatedAtEpochMs = updatedAt,
        deleted = deleted,
    )

    @Test
    fun `a newer server copy of our own link replaces the local one, an unlink included`() = runTest {
        // This device accepted at 600; its push was discarded because another device unlinked at 900.
        localLink(state = "ACCEPTED", updatedAt = 600L)

        pull(links = listOf(serverLink(state = "REVOKED", updatedAt = 900L, deleted = true)))

        val row = database.companionLinkQueries.selectById("friend").awaitAsOne()
        assertEquals("REVOKED", row.state)
        assertTrue(row.deleted)
        assertEquals(900L, row.updatedAtEpochMs)
        assertFalse(row.isDirty, "what the server holds is not ours to push again")
        assertEquals("Sam", row.localName, "a per-device label is never overwritten")
        assertTrue(database.companionLinkQueries.selectAll().awaitAsList().isEmpty())
    }

    @Test
    fun `an older or equal server copy of our own link changes nothing`() = runTest {
        localLink(state = "ACCEPTED", updatedAt = 900L)

        pull(links = listOf(serverLink(state = "REVOKED", updatedAt = 900L, deleted = true), serverLink(state = "INVITED", updatedAt = 300L)))

        val row = database.companionLinkQueries.selectById("friend").awaitAsOne()
        assertEquals("ACCEPTED", row.state)
        assertFalse(row.deleted)
    }

    @Test
    fun `a pulled own link with no local counterpart is not stored`() = runTest {
        pull(links = listOf(serverLink(state = "ACCEPTED", updatedAt = 900L)))

        assertNull(database.companionLinkQueries.selectById("friend").awaitAsOneOrNull())
    }

    private suspend fun localPoolOut(seen: Boolean, updatedAt: Long) {
        database.companionPoolQueries.upsertOut(
            companionUserId = "friend",
            mediaId = "tmdb:movie:1",
            mediaType = "MOVIE",
            title = "Heat",
            posterUrl = null,
            genres = "",
            runtimeMinutes = null,
            started = false,
            seen = seen,
            pinned = false,
            updatedAtEpochMs = updatedAt,
            isDirty = false,
            deleted = false,
            flatrateProviderIds = "",
        )
    }

    private fun serverPool(seen: Boolean, updatedAt: Long) = CompanionPoolEntryChange(
        userId = "me",
        recipientId = "friend",
        mediaId = "tmdb:movie:1",
        mediaType = "MOVIE",
        title = "Heat",
        posterUrl = null,
        genres = "",
        runtimeMinutes = null,
        started = false,
        seen = seen,
        pinned = false,
        updatedAtEpochMs = updatedAt,
        deleted = false,
    )

    @Test
    fun `a newer server copy of our own pool entry replaces the local one`() = runTest {
        localPoolOut(seen = false, updatedAt = 600L)

        pull(pool = listOf(serverPool(seen = true, updatedAt = 900L)))

        assertTrue(database.companionPoolQueries.selectDirtyOut().awaitAsList().isEmpty())
        val kept = database.companionPoolQueries.selectOutForCompanion("friend").awaitAsList().single()
        assertTrue(kept.seen)
        assertEquals(900L, kept.updatedAtEpochMs)
    }

    @Test
    fun `an older server copy of our own pool entry changes nothing`() = runTest {
        localPoolOut(seen = true, updatedAt = 900L)

        pull(pool = listOf(serverPool(seen = false, updatedAt = 600L)))

        assertTrue(database.companionPoolQueries.selectOutForCompanion("friend").awaitAsList().single().seen)
    }
}
