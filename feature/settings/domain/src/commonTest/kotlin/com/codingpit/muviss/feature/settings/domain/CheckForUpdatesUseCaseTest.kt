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
import kotlin.test.assertNull
import kotlin.test.assertTrue

private class StoreFake(initial: UpdateNoticeState = UpdateNoticeState()) : UpdateNoticeStore {
    private val state = MutableStateFlow(initial)
    val attempts = mutableListOf<Long>()
    override fun observe(): Flow<UpdateNoticeState> = state.asStateFlow()
    override suspend fun setEnabled(enabled: Boolean) = state.update { it.copy(enabled = enabled) }
    override suspend fun recordAttempt(checkedAtEpochMs: Long) {
        attempts += checkedAtEpochMs
        state.update { it.copy(checkedAtEpochMs = checkedAtEpochMs) }
    }
    override suspend fun recordLatestVersion(version: String) = state.update { it.copy(latestVersion = version) }
    override suspend fun dismissBanner(version: String) = state.update { it.copy(dismissedVersion = version) }
    fun snapshot(): UpdateNoticeState = state.value
}

private class SourceFake(var answer: String?) : LatestReleaseSource {
    var requests = 0
    override suspend fun latestStableVersion(): String? {
        requests++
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
        assertTrue(store.attempts.isEmpty())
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
        assertEquals(listOf(now), store.attempts)
        assertEquals("1.7.0", store.snapshot().latestVersion)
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
        assertEquals(listOf(now), store.attempts)
        assertEquals("1.6.0", store.snapshot().latestVersion)

        val rc = SourceFake("v1.8.0-rc1")
        useCase(StoreFake(UpdateNoticeState(enabled = true, latestVersion = "1.6.0")), rc).invoke()
        assertEquals(1, rc.requests)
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
    fun the_banner_announces_only_a_version_newer_than_the_dismissed_one() = runTest {
        val version = AppVersion(versionName = "1.6.0", versionCode = 1)
        suspend fun notice(latest: String, dismissed: String?) = ObserveUpdateNoticeUseCase(StoreFake(UpdateNoticeState(enabled = true, latestVersion = latest, dismissedVersion = dismissed)), version)().first()

        assertEquals("1.8.0", notice("1.8.0", dismissed = null).bannerVersion)
        assertEquals("1.8.1", notice("1.8.1", dismissed = "1.8.0").bannerVersion)
        assertNull(notice("1.8.0", dismissed = "1.8.0").bannerVersion)
        // 1.8.0 was withdrawn, so GitHub's latest is 1.7.0 again: still not news.
        assertNull(notice("1.7.0", dismissed = "1.8.0").bannerVersion)
        // Settings keeps offering it.
        assertEquals("1.8.0", notice("1.8.0", dismissed = "1.8.0").availableVersion)
    }

    @Test
    fun a_switched_off_notice_announces_no_version_even_one_an_earlier_check_stored() = runTest {
        val version = AppVersion(versionName = "1.6.0", versionCode = 1)
        val off = StoreFake(UpdateNoticeState(enabled = false, latestVersion = "1.7.0"))

        val notice = ObserveUpdateNoticeUseCase(off, version)().first()

        assertEquals(false, notice.enabled)
        assertNull(notice.availableVersion)
        assertNull(notice.bannerVersion)
    }
}
