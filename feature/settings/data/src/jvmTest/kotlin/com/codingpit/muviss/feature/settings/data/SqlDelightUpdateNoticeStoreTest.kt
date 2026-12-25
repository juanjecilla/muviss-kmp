@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.codingpit.muviss.feature.settings.data

import com.codingpit.muviss.core.common.AppDispatchers
import com.codingpit.muviss.core.database.MuvissDatabase
import com.codingpit.muviss.core.testing.inMemoryDatabase
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SqlDelightUpdateNoticeStoreTest {

    private val dispatcher = UnconfinedTestDispatcher()
    private val dispatchers = object : AppDispatchers {
        override val default: CoroutineDispatcher = dispatcher
        override val io: CoroutineDispatcher = dispatcher
    }
    private val day = 24L * 60 * 60 * 1000

    private fun store(db: MuvissDatabase = inMemoryDatabase()) = SqlDelightUpdateNoticeStore(db.appSettingsQueries, dispatchers, DeviceBackupWrites())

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
        val generation = store.claimAttempt(now = 1_000L, dueBefore = 0L, futureAfter = 1_000L + day)
        assertNotNull(generation)
        assertTrue(store.recordLatestVersion(claimedAt = 1_000L, generation = generation, version = "v1.7.0"))
        val state = store.observe().first()
        assertTrue(state.enabled)
        assertEquals(1_000L, state.checkedAtEpochMs)
        assertEquals("v1.7.0", state.latestVersion)
    }

    @Test
    fun a_later_failed_attempt_keeps_the_version_GitHub_gave_last_time() = runTest {
        val store = store()
        store.setEnabled(true)
        val first = store.claimAttempt(now = 1_000L, dueBefore = 0L, futureAfter = 1_000L + day)
        store.recordLatestVersion(claimedAt = 1_000L, generation = first!!, version = "1.7.0")
        assertNotNull(store.claimAttempt(now = 2_000L, dueBefore = 1_000L, futureAfter = 2_000L + day))
        val state = store.observe().first()
        assertEquals(2_000L, state.checkedAtEpochMs)
        assertEquals("1.7.0", state.latestVersion)
    }

    @Test
    fun a_switch_that_is_off_claims_nothing_and_does_not_recreate_a_row_with_a_stamp() = runTest {
        val db = inMemoryDatabase()
        val store = store(db)
        // A disabled row exists (the person switched it off), then the same store is asked to claim.
        store.setEnabled(false)
        assertNull(store.claimAttempt(now = 5 * day, dueBefore = 4 * day, futureAfter = 6 * day))
        assertNull(store.observe().first().checkedAtEpochMs)
    }

    @Test
    fun overlapping_checks_claim_the_day_once() = runTest {
        val store = store()
        store.setEnabled(true)
        assertNotNull(store.claimAttempt(now = 5 * day, dueBefore = 4 * day, futureAfter = 6 * day))
        // A second check that read the same state before the first stamped it: its claim is refused.
        assertNull(store.claimAttempt(now = 5 * day, dueBefore = 4 * day, futureAfter = 6 * day))
        assertNull(store.claimAttempt(now = 5 * day + 1, dueBefore = 4 * day, futureAfter = 6 * day + 1))
    }

    @Test
    fun a_check_that_read_its_clock_a_moment_earlier_cannot_claim_over_a_newer_stamp() = runTest {
        val store = store()
        store.setEnabled(true)
        assertNotNull(store.claimAttempt(now = 5 * day + 5, dueBefore = 4 * day + 5, futureAfter = 6 * day + 5))
        assertNull(store.claimAttempt(now = 5 * day, dueBefore = 4 * day, futureAfter = 6 * day))
    }

    @Test
    fun a_check_exactly_a_day_old_is_claimable_again_and_a_stamp_more_than_a_day_ahead_is_too() = runTest {
        val store = store()
        store.setEnabled(true)
        store.claimAttempt(now = 5 * day, dueBefore = 4 * day, futureAfter = 6 * day)
        assertNotNull(store.claimAttempt(now = 6 * day, dueBefore = 5 * day, futureAfter = 7 * day))
        // The stored time is now 6 days; a clock moved back to 2 days, more than a day behind it, must not be blocked.
        assertNotNull(store.claimAttempt(now = 2 * day, dueBefore = day, futureAfter = 3 * day))
    }

    @Test
    fun an_off_switch_during_the_request_discards_the_answer() = runTest {
        val store = store()
        store.setEnabled(true)
        val generation = store.claimAttempt(now = 1_000L, dueBefore = 0L, futureAfter = 1_000L + day)
        store.setEnabled(false)
        assertFalse(store.recordLatestVersion(claimedAt = 1_000L, generation = generation!!, version = "1.7.0"))
        assertNull(store.observe().first().latestVersion)
    }

    @Test
    fun an_off_then_on_during_the_request_still_discards_the_answer() = runTest {
        val store = store()
        store.setEnabled(true)
        val generation = store.claimAttempt(now = 1_000L, dueBefore = 0L, futureAfter = 1_000L + day)
        store.setEnabled(false)
        store.setEnabled(true)
        // The row says "on" and the stamp still matches, but the answer belongs to a switch that was turned off.
        assertFalse(store.recordLatestVersion(claimedAt = 1_000L, generation = generation!!, version = "1.7.0"))
        assertNull(store.observe().first().latestVersion)
    }

    @Test
    fun delete_all_data_during_the_request_neither_recreates_the_row_nor_keeps_the_answer() = runTest {
        val db = inMemoryDatabase()
        val store = store(db)
        store.setEnabled(true)
        val generation = store.claimAttempt(now = 1_000L, dueBefore = 0L, futureAfter = 1_000L + day)
        db.appSettingsQueries.deleteRow()
        assertFalse(store.recordLatestVersion(claimedAt = 1_000L, generation = generation!!, version = "1.7.0"))
        assertNull(store.claimAttempt(now = 2_000L, dueBefore = 1_000L, futureAfter = 2_000L + day))
        val state = store.observe().first()
        assertFalse(state.enabled)
        assertNull(state.checkedAtEpochMs)
        assertNull(state.latestVersion)
    }

    @Test
    fun a_switch_tapped_before_Delete_all_data_is_dropped_and_does_not_recreate_the_row() = runTest {
        // The io dispatcher is its own scheduler so the toggle really waits before its write, as it does on a device.
        val io = StandardTestDispatcher(testScheduler)
        val db = inMemoryDatabase()
        val erasures = DeviceBackupWrites()
        val store = SqlDelightUpdateNoticeStore(
            db.appSettingsQueries,
            object : AppDispatchers {
                override val default: CoroutineDispatcher = io
                override val io: CoroutineDispatcher = io
            },
            erasures,
        )
        val toggle = launch { store.setEnabled(true) }
        runCurrent() // the toggle has asked the fence and is waiting for its dispatcher hop
        erasures.erase { db.appSettingsQueries.deleteRow() }
        advanceUntilIdle()
        toggle.join()
        val state = store.observe().first()
        assertFalse(state.enabled)
        assertNull(state.checkedAtEpochMs)
    }
}
