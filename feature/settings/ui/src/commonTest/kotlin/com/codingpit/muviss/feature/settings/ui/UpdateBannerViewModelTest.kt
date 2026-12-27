@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.codingpit.muviss.feature.settings.ui

import com.codingpit.muviss.core.common.AppVersion
import com.codingpit.muviss.feature.settings.domain.ObserveUpdateNoticeUseCase
import com.codingpit.muviss.feature.settings.domain.UpdateNoticeState
import com.codingpit.muviss.feature.settings.domain.UpdateNoticeStore
import com.codingpit.muviss.feature.settings.domain.UpdateSwitchRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** #1348: the banner's state as the app shell sees it, through the view model and its store. */
class UpdateBannerViewModelTest {

    @BeforeTest
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @AfterTest
    fun tearDown() = Dispatchers.resetMain()

    private class FakeStore(initial: UpdateNoticeState) : UpdateNoticeStore {
        val state = MutableStateFlow(initial)
        override fun observe() = state
        override fun switchRequest() = UpdateSwitchRequest(erasures = 0L, atEpochMs = 0L)
        override suspend fun setEnabled(enabled: Boolean, request: UpdateSwitchRequest) = Unit
        override suspend fun claimAttempt(now: Long, dueBefore: Long, futureAfter: Long): Long? = null
        override suspend fun isClaimCurrent(claim: Long) = false
        override suspend fun recordLatestVersion(claim: Long, version: String) = false
        override suspend fun releaseClaim(claim: Long) = Unit
    }

    private fun viewModel(store: FakeStore, platformCanCheck: Boolean) = UpdateBannerViewModel(
        ObserveUpdateNoticeUseCase(store, AppVersion("1.0.0", 1)),
        platformCanCheck,
    )

    @Test
    fun a_platform_without_the_check_has_no_banner_even_with_a_newer_version_stored() = runTest {
        val vm = viewModel(FakeStore(UpdateNoticeState(enabled = true, latestVersion = "2.0.0")), platformCanCheck = false)

        assertNull(vm.version.first())
    }

    @Test
    fun a_switched_off_notice_has_no_banner_even_with_a_newer_version_stored() = runTest {
        val vm = viewModel(FakeStore(UpdateNoticeState(enabled = false, latestVersion = "2.0.0")), platformCanCheck = true)

        assertNull(vm.version.first())
    }

    @Test
    fun a_newer_version_shows_on_desktop() = runTest {
        val vm = viewModel(FakeStore(UpdateNoticeState(enabled = true, latestVersion = "2.0.0")), platformCanCheck = true)

        assertEquals("2.0.0", vm.version.first())
    }

    @Test
    fun dismissing_hides_the_banner_and_a_newer_version_brings_it_back() = runTest {
        val store = FakeStore(UpdateNoticeState(enabled = true, latestVersion = "2.0.0"))
        val vm = viewModel(store, platformCanCheck = true)

        vm.dismiss("2.0.0")
        assertNull(vm.version.first())

        store.state.value = UpdateNoticeState(enabled = true, latestVersion = "2.1.0")
        assertEquals("2.1.0", vm.version.first())
    }

    @Test
    fun dismissing_the_shown_version_does_not_hide_a_newer_one_that_arrived_before_the_tap() = runTest {
        val store = FakeStore(UpdateNoticeState(enabled = true, latestVersion = "2.1.0"))
        val vm = viewModel(store, platformCanCheck = true)

        vm.dismiss("2.0.0")

        assertEquals("2.1.0", vm.version.first())
    }

    @Test
    fun an_older_or_equal_version_never_shows() = runTest {
        val vm = viewModel(FakeStore(UpdateNoticeState(enabled = true, latestVersion = "1.0.0")), platformCanCheck = true)

        assertNull(vm.version.first())
    }
}
