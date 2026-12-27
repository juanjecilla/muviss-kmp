package com.codingpit.muviss.feature.settings.domain

import com.codingpit.muviss.core.common.AppClock
import com.codingpit.muviss.core.common.AppVersion
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Mirrors the store's contract: a claim needs the switch on and a due stamp, and names itself; Off and an erase drop the name. */
private class StoreFake(initial: UpdateNoticeState = UpdateNoticeState()) : UpdateNoticeStore {
    private val state = MutableStateFlow(initial)
    private var claim: Long? = null
    private var nextClaim = 0L
    val claims = mutableListOf<Long>()

    /** Runs right after a successful claim, before the caller's next step: lets a test change the switch in between. */
    var afterClaim: (() -> Unit)? = null
    override fun observe(): Flow<UpdateNoticeState> = state.asStateFlow()
    override fun switchRequest(): UpdateSwitchRequest = UpdateSwitchRequest(erasures = 0L, atEpochMs = 0L)
    override suspend fun setEnabled(enabled: Boolean, request: UpdateSwitchRequest) = forceState(enabled)
    override suspend fun claimAttempt(now: Long, dueBefore: Long, futureAfter: Long): Long? {
        val current = state.value
        val checked = current.checkedAtEpochMs
        val due = checked == null || checked <= dueBefore || checked > futureAfter
        if (!current.enabled || !due) return null
        claims += now
        state.update { it.copy(checkedAtEpochMs = now) }
        val owned = ++nextClaim
        claim = owned
        afterClaim?.invoke()
        return owned
    }
    override suspend fun isClaimCurrent(claim: Long): Boolean = state.value.enabled && this.claim == claim
    override suspend fun recordLatestVersion(claim: Long, version: String): Boolean {
        check(!writesFail) { "disk full" }
        if (!isClaimCurrent(claim)) return false
        state.update { it.copy(latestVersion = version) }
        return true
    }
    override suspend fun releaseClaim(claim: Long) {
        if (this.claim != claim) return
        this.claim = null
        state.update { it.copy(checkedAtEpochMs = null) }
    }

    /** Makes the answer's write fail, as a database error would. */
    var writesFail = false
    fun snapshot(): UpdateNoticeState = state.value

    /** What another screen, another process or Delete all data does to the row while a check is in flight. */
    fun forceState(enabled: Boolean, checkedAt: Long? = state.value.checkedAtEpochMs) {
        if (!enabled || checkedAt == null) claim = null
        state.update { it.copy(enabled = enabled, checkedAtEpochMs = checkedAt) }
    }
}

private class SourceFake(var answer: String?) : LatestReleaseSource {
    var requests = 0

    /** Runs while the request is in flight, so a test can change the switch, erase the row or start another check under it. */
    var onRequest: (suspend () -> Unit)? = null
    override suspend fun latestStableVersion(): String? {
        requests++
        onRequest?.let { hook ->
            onRequest = null
            hook()
        }
        return answer
    }
}

private class FixedClock(var now: Long) : AppClock {
    override fun nowEpochMs(): Long = now
}

class CheckForUpdatesUseCaseTest {

    private val now = 10 * UPDATE_CHECK_INTERVAL_MS

    private fun useCase(store: StoreFake, source: SourceFake, clock: AppClock = FixedClock(now), supported: Boolean = true) = CheckForUpdatesUseCase(store, source, clock, supported)

    @Test
    fun a_switch_that_is_off_makes_no_request_at_all() = runTest {
        val store = StoreFake()
        val source = SourceFake("1.7.0")
        useCase(store, source).invoke()
        assertEquals(0, source.requests)
        assertTrue(store.claims.isEmpty())
    }

    @Test
    fun a_platform_that_does_not_offer_the_notice_makes_no_request_even_when_switched_on() = runTest {
        val store = StoreFake(UpdateNoticeState(enabled = true))
        val source = SourceFake("1.7.0")
        useCase(store, source, supported = false).invoke()
        assertEquals(0, source.requests)
    }

    @Test
    fun an_enabled_check_that_is_due_stamps_the_attempt_and_stores_the_stable_version() = runTest {
        val store = StoreFake(UpdateNoticeState(enabled = true))
        val source = SourceFake("v1.7.0")
        useCase(store, source).invoke()
        assertEquals(1, source.requests)
        assertEquals(listOf(now), store.claims)
        assertEquals("v1.7.0", store.snapshot().latestVersion)
    }

    @Test
    fun a_check_within_the_day_is_not_repeated() = runTest {
        val store = StoreFake(UpdateNoticeState(enabled = true, checkedAtEpochMs = now - UPDATE_CHECK_INTERVAL_MS + 1))
        val source = SourceFake("1.7.0")
        useCase(store, source).invoke()
        assertEquals(0, source.requests)
    }

    @Test
    fun a_check_exactly_a_day_old_is_due_again() = runTest {
        val store = StoreFake(UpdateNoticeState(enabled = true, checkedAtEpochMs = now - UPDATE_CHECK_INTERVAL_MS))
        val source = SourceFake("1.7.0")
        useCase(store, source).invoke()
        assertEquals(1, source.requests)
    }

    @Test
    fun a_stored_time_in_the_future_counts_as_due_so_a_moved_clock_cannot_block_checks() = runTest {
        val store = StoreFake(UpdateNoticeState(enabled = true, checkedAtEpochMs = now + 5 * UPDATE_CHECK_INTERVAL_MS))
        val source = SourceFake("1.7.0")
        useCase(store, source).invoke()
        assertEquals(1, source.requests)
    }

    @Test
    fun a_failed_or_pre_release_answer_stamps_the_attempt_but_keeps_the_last_good_version() = runTest {
        val store = StoreFake(UpdateNoticeState(enabled = true, latestVersion = "1.6.0"))
        val source = SourceFake(null)
        useCase(store, source).invoke()
        assertEquals(listOf(now), store.claims)
        assertEquals("1.6.0", store.snapshot().latestVersion)

        val rc = SourceFake("v1.8.0-rc1")
        useCase(StoreFake(UpdateNoticeState(enabled = true, latestVersion = "1.6.0")), rc).invoke()
        assertEquals(1, rc.requests)
    }

    @Test
    fun a_check_whose_clock_read_a_moment_earlier_does_not_claim_over_a_newer_claim() = runTest {
        val store = StoreFake(UpdateNoticeState(enabled = true))
        val source = SourceFake("1.7.0")
        useCase(store, source).invoke()
        // A second check read its clock a few milliseconds before the first one claimed, and only now runs.
        useCase(store, source, clock = FixedClock(now - 5)).invoke()
        assertEquals(1, store.claims.size)
        assertEquals(1, source.requests)
    }

    @Test
    fun overlapping_checks_from_separate_instances_claim_once_and_ask_once() = runTest {
        val store = StoreFake(UpdateNoticeState(enabled = true))
        val source = SourceFake("1.7.0")
        // A second Settings job starts while the first one's request is in flight: it finds the day already claimed.
        source.onRequest = { useCase(store, source).invoke() }
        useCase(store, source).invoke()
        assertEquals(1, store.claims.size)
        assertEquals(1, source.requests)
        assertEquals("1.7.0", store.snapshot().latestVersion)
    }

    @Test
    fun an_off_switch_that_lands_after_the_claim_sends_no_request() = runTest {
        val store = StoreFake(UpdateNoticeState(enabled = true))
        val source = SourceFake("1.7.0")
        store.afterClaim = { store.forceState(false) }
        useCase(store, source).invoke()
        assertEquals(0, source.requests)
        assertNull(store.snapshot().latestVersion)
    }

    @Test
    fun an_off_then_on_that_lands_after_the_claim_sends_no_request() = runTest {
        // Another process turns the switch off and on again between the claim and the request: the claim is gone.
        val store = StoreFake(UpdateNoticeState(enabled = true))
        val source = SourceFake("1.7.0")
        store.afterClaim = {
            store.forceState(false)
            store.forceState(true)
        }
        useCase(store, source).invoke()
        assertEquals(0, source.requests)
        assertNull(store.snapshot().latestVersion)
    }

    @Test
    fun an_off_switch_during_the_request_discards_the_answer() = runTest {
        val store = StoreFake(UpdateNoticeState(enabled = true))
        val source = SourceFake("1.7.0")
        source.onRequest = { store.forceState(false) }
        useCase(store, source).invoke()
        assertEquals(1, source.requests)
        assertNull(store.snapshot().latestVersion)
    }

    @Test
    fun an_off_then_on_during_the_request_still_discards_the_answer() = runTest {
        val store = StoreFake(UpdateNoticeState(enabled = true))
        val source = SourceFake("1.7.0")
        source.onRequest = {
            store.forceState(false)
            store.forceState(true)
        }
        useCase(store, source).invoke()
        assertEquals(1, source.requests)
        assertNull(store.snapshot().latestVersion)
    }

    @Test
    fun delete_all_data_during_the_request_discards_the_answer_and_recreates_nothing() = runTest {
        val store = StoreFake(UpdateNoticeState(enabled = true))
        val source = SourceFake("1.7.0")
        source.onRequest = { store.forceState(enabled = false, checkedAt = null) }
        useCase(store, source).invoke()
        assertNull(store.snapshot().latestVersion)
        assertNull(store.snapshot().checkedAtEpochMs)
        assertFalse(store.snapshot().enabled)
    }

    @Test
    fun the_notice_shows_only_a_version_newer_than_the_running_build() = runTest {
        val version = AppVersion(versionName = "1.6.0", versionCode = 1)
        val newer = StoreFake(UpdateNoticeState(enabled = true, latestVersion = "1.7.0"))
        assertEquals("1.7.0", ObserveUpdateNoticeUseCase(newer, version)().first().availableVersion)

        val same = StoreFake(UpdateNoticeState(enabled = true, latestVersion = "1.6.0"))
        assertNull(ObserveUpdateNoticeUseCase(same, version)().first().availableVersion)

        val dev = StoreFake(UpdateNoticeState(enabled = true, latestVersion = "1.7.0"))
        assertNull(ObserveUpdateNoticeUseCase(dev, AppVersion(versionName = "dev", versionCode = 0))().first().availableVersion)
        assertEquals("1.7.0", ObserveUpdateNoticeUseCase(dev, version)().first().availableVersion)
    }

    @Test
    fun a_switched_off_notice_announces_no_version_even_one_an_earlier_check_stored() = runTest {
        val version = AppVersion(versionName = "1.6.0", versionCode = 1)
        val off = StoreFake(UpdateNoticeState(enabled = false, latestVersion = "1.7.0"))

        val notice = ObserveUpdateNoticeUseCase(off, version)().first()

        assertEquals(false, notice.enabled)
        assertNull(notice.availableVersion)
    }

    @Test
    fun an_answer_that_cannot_be_stored_gives_the_day_back_so_the_next_visit_checks_again() = runTest {
        val store = StoreFake(UpdateNoticeState(enabled = true))
        store.writesFail = true
        val source = SourceFake("v1.7.0")
        useCase(store, source).invoke()
        assertNull(store.snapshot().checkedAtEpochMs)

        store.writesFail = false
        useCase(store, source).invoke()
        assertEquals(2, source.requests)
        assertEquals("v1.7.0", store.snapshot().latestVersion)
    }
}
