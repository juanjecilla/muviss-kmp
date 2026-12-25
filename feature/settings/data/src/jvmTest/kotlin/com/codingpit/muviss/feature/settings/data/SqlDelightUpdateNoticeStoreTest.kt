@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.codingpit.muviss.feature.settings.data

import com.codingpit.muviss.core.common.AppDispatchers
import com.codingpit.muviss.core.database.MuvissDatabase
import com.codingpit.muviss.core.testing.inMemoryDatabase
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SqlDelightUpdateNoticeStoreTest {

    private val dispatcher = UnconfinedTestDispatcher()
    private val dispatchers = object : AppDispatchers {
        override val default: CoroutineDispatcher = dispatcher
        override val io: CoroutineDispatcher = dispatcher
    }
    private val day = 24L * 60 * 60 * 1000

    private fun store(db: MuvissDatabase = inMemoryDatabase()) = SqlDelightUpdateNoticeStore(db.appSettingsQueries, dispatchers)

    @Test
    fun a_fresh_install_has_the_notice_off_and_nothing_recorded() = runTest {
        val state = store().observe().first()
        assertFalse(state.enabled)
        assertNull(state.checkedAtEpochMs)
        assertNull(state.latestVersion)
    }

    @Test
    fun the_switch_and_the_last_check_persist_on_the_device() = runTest {
        val store = store()
        store.setEnabled(true)
        assertTrue(store.claimAttempt(now = 1_000L, dueBefore = 0L))
        assertTrue(store.recordLatestVersion(claimedAt = 1_000L, version = "1.7.0"))
        val state = store.observe().first()
        assertTrue(state.enabled)
        assertEquals(1_000L, state.checkedAtEpochMs)
        assertEquals("1.7.0", state.latestVersion)
    }

    @Test
    fun a_failed_later_attempt_keeps_the_version_GitHub_gave_last_time() = runTest {
        val store = store()
        store.setEnabled(true)
        store.claimAttempt(now = 1_000L, dueBefore = 0L)
        store.recordLatestVersion(claimedAt = 1_000L, version = "1.7.0")
        assertTrue(store.claimAttempt(now = 2_000L, dueBefore = 1_000L))
        val state = store.observe().first()
        assertEquals(2_000L, state.checkedAtEpochMs)
        assertEquals("1.7.0", state.latestVersion)
    }

    @Test
    fun a_switch_that_is_off_claims_nothing() = runTest {
        assertFalse(store().claimAttempt(now = 5 * day, dueBefore = 4 * day))
        assertNull(store().observe().first().checkedAtEpochMs)
    }

    @Test
    fun overlapping_checks_claim_the_day_once() = runTest {
        val store = store()
        store.setEnabled(true)
        assertTrue(store.claimAttempt(now = 5 * day, dueBefore = 4 * day))
        // A second check that read the same state before the first stamped it: its claim is refused.
        assertFalse(store.claimAttempt(now = 5 * day, dueBefore = 4 * day))
        assertFalse(store.claimAttempt(now = 5 * day + 1, dueBefore = 4 * day))
    }

    @Test
    fun a_check_exactly_a_day_old_is_claimable_again_and_a_future_stamp_is_too() = runTest {
        val store = store()
        store.setEnabled(true)
        store.claimAttempt(now = 5 * day, dueBefore = 4 * day)
        assertTrue(store.claimAttempt(now = 6 * day, dueBefore = 5 * day))
        // The stored time is now 6 days; a clock that moved back to 2 days must not be blocked by it.
        assertTrue(store.claimAttempt(now = 2 * day, dueBefore = day))
    }

    @Test
    fun an_off_switch_during_the_request_discards_the_answer() = runTest {
        val store = store()
        store.setEnabled(true)
        store.claimAttempt(now = 1_000L, dueBefore = 0L)
        store.setEnabled(false)
        assertFalse(store.recordLatestVersion(claimedAt = 1_000L, version = "1.7.0"))
        assertNull(store.observe().first().latestVersion)
    }

    @Test
    fun delete_all_data_during_the_request_neither_recreates_the_row_nor_keeps_the_answer() = runTest {
        val db = inMemoryDatabase()
        val store = store(db)
        store.setEnabled(true)
        store.claimAttempt(now = 1_000L, dueBefore = 0L)
        db.appSettingsQueries.deleteRow()
        assertFalse(store.recordLatestVersion(claimedAt = 1_000L, version = "1.7.0"))
        // The late claim-side call finds no row either, so nothing is recreated with a stamp.
        assertFalse(store.claimAttempt(now = 2_000L, dueBefore = 1_000L))
        val state = store.observe().first()
        assertFalse(state.enabled)
        assertNull(state.checkedAtEpochMs)
        assertNull(state.latestVersion)
    }
}
