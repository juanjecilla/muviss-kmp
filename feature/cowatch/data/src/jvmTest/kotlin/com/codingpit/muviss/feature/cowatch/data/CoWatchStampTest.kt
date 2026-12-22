@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.codingpit.muviss.feature.cowatch.data

import com.codingpit.muviss.core.testing.FakeClock
import com.codingpit.muviss.core.testing.inMemoryDatabase
import com.codingpit.muviss.feature.cowatch.domain.InviteCode
import com.codingpit.muviss.feature.cowatch.domain.PoolItem
import com.codingpit.muviss.models.MediaId
import com.codingpit.muviss.models.MediaType
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private const val FRIEND = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"

/**
 * #1752: the server drops a write older than the row it holds and still answers 2xx. A device whose clock was set
 * back after its rows were sent must stamp the next edit after them, or an unlink leaves the shared pool readable.
 */
class CoWatchStampTest {

    private val database = inMemoryDatabase()
    private val clock = FakeClock(5_000L)
    private val repository = SqlDelightCoWatchRepository(database, GateSyncBackend(grantedUntil = 10_000L), clock, GateDispatchers(UnconfinedTestDispatcher()))

    private fun item(id: String, title: String = "Title $id") = PoolItem(MediaId.tmdbMovie(id), MediaType.MOVIE, title, null, emptyList(), 100, started = false, seen = false, pinned = false)

    private fun linkStamp() = database.companionLinkQueries.selectById(FRIEND).executeAsOne().updatedAtEpochMs

    private fun poolStamps() = database.companionPoolQueries.selectDirtyOut().executeAsList().associate { it.title to it.updatedAtEpochMs }

    /** Linked, with two titles published at 5 000, and the clock then set back to 1 000. */
    private suspend fun publishedThenClockSetBack() {
        database.libraryOwnedBy("me")
        database.companionLinkQueries.upsert(FRIEND, null, "nonce", "ACCEPTED", "ACCEPTED", 1L, 5_000L, true, false)
        repository.publishPool("me", listOf(item("1"), item("2")))
        clock.epochMs = 1_000L
    }

    @Test
    fun `an unlink is stamped after the link and after every title it withdraws`() = runTest {
        publishedThenClockSetBack()

        repository.unlink(FRIEND)

        assertEquals(5_001L, linkStamp())
        assertEquals(mapOf("Title 1" to 5_001L, "Title 2" to 5_001L), poolStamps())
        assertTrue(database.companionPoolQueries.selectOutForCompanion(FRIEND).executeAsList().isEmpty())
    }

    @Test
    fun `confirming and accepting again are stamped after the link`() = runTest {
        publishedThenClockSetBack()

        assertTrue(repository.confirmCompanion(FRIEND).isSuccess)
        assertEquals(5_001L, linkStamp())
        assertTrue(repository.acceptInvite("me", InviteCode(FRIEND, "0123456789abcdef")).isSuccess)
        assertEquals(5_002L, linkStamp())
    }

    @Test
    fun `a title changed, withdrawn or published again is stamped after its row`() = runTest {
        publishedThenClockSetBack()

        repository.publishPool("me", listOf(item("1", title = "Changed")))
        assertEquals(mapOf("Changed" to 5_001L, "Title 2" to 5_001L), poolStamps())

        repository.publishPool("me", listOf(item("1", title = "Changed"), item("2")))
        assertEquals(mapOf("Changed" to 5_001L, "Title 2" to 5_002L), poolStamps(), "published again over its tombstone")
    }

    @Test
    fun `a clock that is not behind stamps with the time`() = runTest {
        publishedThenClockSetBack()
        clock.epochMs = 9_000L

        repository.publishPool("me", listOf(item("3")))
        assertEquals(mapOf("Title 1" to 9_000L, "Title 2" to 9_000L, "Title 3" to 9_000L), poolStamps())
        repository.unlink(FRIEND)
        assertEquals(9_000L, linkStamp())
    }
}
