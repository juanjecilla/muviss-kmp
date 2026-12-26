@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.codingpit.muviss.feature.settings.data

import app.cash.sqldelight.async.coroutines.awaitAsOneOrNull
import com.codingpit.muviss.core.common.AppDispatchers
import com.codingpit.muviss.core.database.MuvissDatabase
import com.codingpit.muviss.core.testing.FakeClock
import com.codingpit.muviss.core.testing.inMemoryDatabase
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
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

    private val clock = FakeClock(1L)

    // One store is one process: its own erase counter, the database shared.
    private fun store(db: MuvissDatabase = inMemoryDatabase()) = SqlDelightUpdateNoticeStore(db, dispatchers, DeviceBackupWrites(), clock)

    /** A tap made now, written now: the common case. Each tap is a millisecond after the last, as a person's are. */
    private suspend fun SqlDelightUpdateNoticeStore.toggle(enabled: Boolean) {
        clock.epochMs++
        setEnabled(enabled, switchRequest())
    }

    /** A check that reaches its claim when the clock reads [now]. */
    private suspend fun SqlDelightUpdateNoticeStore.claimAt(now: Long): Long? {
        clock.epochMs = now
        return claimAttempt(intervalMs = day)
    }

    // What Delete all data does to these tables in another process: its in-memory fence is not ours.
    private suspend fun MuvissDatabase.eraseElsewhere(at: Long) = transaction {
        appSettingsQueries.deleteRow()
        localEraseQueries.recordErase(at)
    }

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
        store.toggle(true)
        val claim = store.claimAt(1_000L)
        assertNotNull(claim)
        assertTrue(store.recordLatestVersion(claim = claim, version = "v1.7.0"))
        val state = store.observe().first()
        assertTrue(state.enabled)
        assertEquals(1_000L, state.checkedAtEpochMs)
        assertEquals("v1.7.0", state.latestVersion)
    }

    @Test
    fun a_later_failed_attempt_keeps_the_version_GitHub_gave_last_time() = runTest {
        val store = store()
        store.toggle(true)
        val first = store.claimAt(1_000L)
        store.recordLatestVersion(claim = first!!, version = "1.7.0")
        assertNotNull(store.claimAt(1_000L + day))
        val state = store.observe().first()
        assertEquals(1_000L + day, state.checkedAtEpochMs)
        assertEquals("1.7.0", state.latestVersion)
    }

    @Test
    fun a_switch_that_is_off_claims_nothing_and_does_not_recreate_a_row_with_a_stamp() = runTest {
        val db = inMemoryDatabase()
        val store = store(db)
        // A disabled row exists (the person switched it off), then the same store is asked to claim.
        store.toggle(false)
        assertNull(store.claimAt(5 * day))
        assertNull(store.observe().first().checkedAtEpochMs)
    }

    @Test
    fun overlapping_checks_claim_the_day_once() = runTest {
        val store = store()
        store.toggle(true)
        assertNotNull(store.claimAt(5 * day))
        // A second check that read the same state before the first stamped it: its claim is refused.
        assertNull(store.claimAt(5 * day))
        assertNull(store.claimAt(5 * day + 1))
    }

    @Test
    fun a_check_that_read_its_clock_a_moment_earlier_cannot_claim_over_a_newer_stamp() = runTest {
        val store = store()
        store.toggle(true)
        assertNotNull(store.claimAt(5 * day + 5))
        assertNull(store.claimAt(5 * day))
    }

    // #1935: the clock is read by the write itself, not when the check was asked for.
    @Test
    fun the_claim_is_stamped_with_the_time_it_is_written_not_the_time_it_was_asked_for() = runTest {
        val io = StandardTestDispatcher(testScheduler)
        val db = inMemoryDatabase()
        store(db).toggle(true)
        val waiting = SqlDelightUpdateNoticeStore(
            db,
            object : AppDispatchers {
                override val default: CoroutineDispatcher = io
                override val io: CoroutineDispatcher = io
            },
            DeviceBackupWrites(),
            clock,
        )
        clock.epochMs = 1_000L
        val claim = launch(start = CoroutineStart.UNDISPATCHED) { waiting.claimAttempt(intervalMs = day) }
        clock.epochMs = 2 * day
        claim.join()
        assertEquals(2 * day, store(db).observe().first().checkedAtEpochMs)
    }

    @Test
    fun a_check_exactly_a_day_old_is_claimable_again_and_a_stamp_more_than_a_day_ahead_is_too() = runTest {
        val store = store()
        store.toggle(true)
        store.claimAt(5 * day)
        assertNotNull(store.claimAt(6 * day))
        // The stored time is now 6 days; a clock moved back to 2 days, more than a day behind it, must not be blocked.
        assertNotNull(store.claimAt(2 * day))
    }

    @Test
    fun an_off_switch_during_the_request_discards_the_answer() = runTest {
        val store = store()
        store.toggle(true)
        val claim = store.claimAt(1_000L)
        store.toggle(false)
        assertFalse(store.recordLatestVersion(claim = claim!!, version = "1.7.0"))
        assertNull(store.observe().first().latestVersion)
    }

    @Test
    fun an_off_then_on_during_the_request_still_discards_the_answer() = runTest {
        val store = store()
        store.toggle(true)
        val claim = store.claimAt(1_000L)
        store.toggle(false)
        store.toggle(true)
        // The row says "on" and the stamp still matches, but the answer belongs to a switch that was turned off.
        assertFalse(store.recordLatestVersion(claim = claim!!, version = "1.7.0"))
        assertNull(store.observe().first().latestVersion)
    }

    @Test
    fun delete_all_data_during_the_request_neither_recreates_the_row_nor_keeps_the_answer() = runTest {
        val db = inMemoryDatabase()
        val store = store(db)
        store.toggle(true)
        val claim = store.claimAt(1_000L)
        db.appSettingsQueries.deleteRow()
        assertFalse(store.recordLatestVersion(claim = claim!!, version = "1.7.0"))
        assertNull(store.claimAt(2_000L))
        val state = store.observe().first()
        assertFalse(state.enabled)
        assertNull(state.checkedAtEpochMs)
        assertNull(state.latestVersion)
    }

    @Test
    fun a_repeated_timestamp_after_an_erase_cannot_take_the_answer_of_the_old_claim() = runTest {
        val db = inMemoryDatabase()
        val store = store(db)
        store.toggle(true)
        val old = store.claimAt(1_000L)
        db.appSettingsQueries.deleteRow()
        store.toggle(true)
        // The clock repeats the same millisecond: the new claim has the same stamp, but a claim of its own.
        assertNotNull(store.claimAt(1_000L))
        assertFalse(store.recordLatestVersion(claim = old!!, version = "1.7.0"))
        assertNull(store.observe().first().latestVersion)
    }

    @Test
    fun a_switch_tapped_before_Delete_all_data_is_dropped_and_does_not_recreate_the_row() = runTest {
        // The io dispatcher is its own scheduler so the toggle really waits before its write, as it does on a device.
        val io = StandardTestDispatcher(testScheduler)
        val db = inMemoryDatabase()
        val erasures = DeviceBackupWrites()
        val store = SqlDelightUpdateNoticeStore(
            db,
            object : AppDispatchers {
                override val default: CoroutineDispatcher = io
                override val io: CoroutineDispatcher = io
            },
            erasures,
            clock,
        )
        // The tap is read before the erase, then waits for its write; the erase runs while the write waits.
        val requested = store.switchRequest()
        val toggle = launch(start = CoroutineStart.UNDISPATCHED) { store.setEnabled(true, requested) }
        erasures.erase { db.appSettingsQueries.deleteRow() }
        advanceUntilIdle()
        toggle.join()
        val state = store.observe().first()
        assertFalse(state.enabled)
        assertNull(state.checkedAtEpochMs)
    }

    @Test
    fun a_switch_tapped_before_Delete_all_data_in_another_process_does_not_recreate_the_row() = runTest {
        val db = inMemoryDatabase()
        val tapping = store(db)
        clock.epochMs = 100L
        val requested = tapping.switchRequest()
        // The other process erases, and something there reads its settings again, which puts a default row back.
        db.eraseElsewhere(at = 200L)
        db.appSettingsQueries.ensureRow()
        clock.epochMs = 300L
        tapping.setEnabled(true, requested)
        assertFalse(tapping.observe().first().enabled)
        assertNull(tapping.claimAt(300L))
    }

    @Test
    fun a_switch_tapped_before_Delete_all_data_in_another_process_does_not_recreate_a_missing_row() = runTest {
        val db = inMemoryDatabase()
        val tapping = store(db)
        clock.epochMs = 100L
        val requested = tapping.switchRequest()
        db.eraseElsewhere(at = 100L)
        tapping.setEnabled(true, requested)
        assertNull(db.appSettingsQueries.selectSettings().awaitAsOneOrNull(), "a tap made in the same millisecond as the erase loses to it")
    }

    @Test
    fun a_switch_tapped_after_Delete_all_data_in_another_process_is_written() = runTest {
        val db = inMemoryDatabase()
        val tapping = store(db)
        db.eraseElsewhere(at = 200L)
        clock.epochMs = 300L
        tapping.toggle(true)
        assertTrue(tapping.observe().first().enabled)
    }

    @Test
    fun an_off_in_another_process_revokes_the_claim_before_the_request_and_refuses_the_answer() = runTest {
        val db = inMemoryDatabase()
        val checking = store(db)
        val other = store(db)
        checking.toggle(true)
        val claim = checking.claimAt(1_000L)!!
        assertTrue(checking.isClaimCurrent(claim))
        other.toggle(false)
        assertFalse(checking.isClaimCurrent(claim))
        assertFalse(checking.recordLatestVersion(claim = claim, version = "1.7.0"))
        assertNull(other.observe().first().latestVersion)
    }

    @Test
    fun an_off_then_on_in_another_process_still_revokes_the_claim_and_keeps_the_daily_bound() = runTest {
        val db = inMemoryDatabase()
        val checking = store(db)
        val other = store(db)
        checking.toggle(true)
        val claim = checking.claimAt(1_000L)!!
        other.toggle(false)
        other.toggle(true)
        assertFalse(checking.isClaimCurrent(claim))
        assertFalse(checking.recordLatestVersion(claim = claim, version = "1.7.0"))
        assertNull(other.observe().first().latestVersion)
        // Off kept the stamp: switching back on inside the day does not make a second request.
        assertNull(other.claimAt(2_000L))
    }

    @Test
    fun Delete_all_data_in_another_process_revokes_the_claim_even_once_the_row_is_back() = runTest {
        val db = inMemoryDatabase()
        val checking = store(db)
        checking.toggle(true)
        val claim = checking.claimAt(1_000L)!!
        db.eraseElsewhere(at = 1_500L)
        clock.epochMs = 2_000L
        store(db).toggle(true)
        assertFalse(checking.isClaimCurrent(claim))
        assertFalse(checking.recordLatestVersion(claim = claim, version = "1.7.0"))
    }

    @Test
    fun the_latest_erase_wins_so_a_corrected_clock_replaces_a_stamp_left_ahead() = runTest {
        val db = inMemoryDatabase()
        db.localEraseQueries.recordErase(500L)
        db.localEraseQueries.recordErase(200L)
        assertEquals(200L, db.localEraseQueries.selectLastErase().awaitAsOneOrNull())
    }

    @Test
    fun an_erase_stamped_far_ahead_of_the_tap_by_a_wrong_clock_does_not_lock_the_switch() = runTest {
        val db = inMemoryDatabase()
        // Delete all data ran while the clock was a day ahead; the clock has since been corrected.
        db.eraseElsewhere(at = 10 * day)
        clock.epochMs = 9 * day
        val store = store(db)
        store.toggle(true)
        assertTrue(store.observe().first().enabled)
        store.toggle(false)
        assertFalse(store.observe().first().enabled)
    }

    @Test
    fun a_pending_On_in_one_process_does_not_undo_a_newer_Off_in_another() = runTest {
        val db = inMemoryDatabase()
        val slow = store(db)
        val other = store(db)
        clock.epochMs = 1_000L
        val pending = slow.switchRequest()
        // The other process turns the switch on and off after the tap, before the slow tap is written.
        other.toggle(true)
        other.toggle(false)
        slow.setEnabled(true, pending)
        assertFalse(other.observe().first().enabled)
    }

    @Test
    fun an_On_tapped_after_the_last_switch_write_in_another_process_is_written() = runTest {
        val db = inMemoryDatabase()
        store(db).toggle(false)
        store(db).toggle(true)
        assertTrue(store(db).observe().first().enabled)
    }

    @Test
    fun a_switch_stamp_left_far_ahead_by_a_wrong_clock_does_not_lock_the_switch_off() = runTest {
        val db = inMemoryDatabase()
        val store = store(db)
        clock.epochMs = 10 * day
        store.toggle(false)
        clock.epochMs = 9 * day
        store.toggle(true)
        assertTrue(store.observe().first().enabled)
    }

    @Test
    fun a_fresh_Off_after_a_clock_correction_is_written_even_just_before_an_erase_stamp() = runTest {
        val db = inMemoryDatabase()
        val store = store(db)
        db.eraseElsewhere(at = 10_000L)
        clock.epochMs = 10_001L
        store.toggle(true)
        val claim = store.claimAt(10_002L)!!
        // The clock moves back a minute; the person turns the switch off.
        clock.epochMs = 10_000L - 60_000L
        store.toggle(false)
        assertFalse(store.observe().first().enabled)
        assertFalse(store.isClaimCurrent(claim))
    }

    @Test
    fun an_On_that_waited_longer_than_the_tolerance_still_loses_to_an_erase_in_another_process() = runTest {
        val db = inMemoryDatabase()
        val tapping = store(db)
        clock.epochMs = 1_000L
        val requested = tapping.switchRequest()
        db.eraseElsewhere(at = 302_000L)
        clock.epochMs = 302_500L
        tapping.setEnabled(true, requested)
        assertNull(db.appSettingsQueries.selectSettings().awaitAsOneOrNull())
    }

    @Test
    fun an_On_that_waited_longer_than_the_tolerance_still_loses_to_a_newer_Off_in_another_process() = runTest {
        val db = inMemoryDatabase()
        val slow = store(db)
        val other = store(db)
        clock.epochMs = 1_000L
        val pending = slow.switchRequest()
        clock.epochMs = 399_999L
        other.toggle(false)
        clock.epochMs = 400_001L
        slow.setEnabled(true, pending)
        assertFalse(other.observe().first().enabled)
    }

    @Test
    fun a_late_older_Off_keeps_the_newer_Off_stamp_so_a_pending_On_stays_refused() = runTest {
        val db = inMemoryDatabase()
        val slow = store(db)
        val other = store(db)
        clock.epochMs = 1_000L
        val pendingOff = slow.switchRequest()
        clock.epochMs = 2_000L
        val pendingOn = slow.switchRequest()
        clock.epochMs = 3_000L
        other.setEnabled(false, other.switchRequest())
        clock.epochMs = 3_500L
        slow.setEnabled(false, pendingOff)
        slow.setEnabled(true, pendingOn)
        assertFalse(other.observe().first().enabled)
        assertEquals(3_000L, db.appSettingsQueries.selectSettings().awaitAsOneOrNull()?.updateCheckSwitchedAtEpochMs)
    }

    @Test
    fun an_Off_tapped_before_a_Delete_all_data_that_failed_is_still_written() = runTest {
        val db = inMemoryDatabase()
        val erasures = DeviceBackupWrites()
        val store = SqlDelightUpdateNoticeStore(db, dispatchers, erasures, clock)
        store.toggle(true)
        val claim = store.claimAt(1_000L)!!
        val off = store.switchRequest()
        // The erase counts itself before its transaction, then fails: the row and the claim are still there.
        runCatching { erasures.erase { error("disk full") } }
        store.setEnabled(false, off)
        assertFalse(store.observe().first().enabled)
        assertFalse(store.isClaimCurrent(claim))
    }
}
