@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.codingpit.muviss.feature.settings.ui

import com.codingpit.muviss.core.common.AppVersion
import com.codingpit.muviss.feature.settings.domain.DismissUpdateBannerUseCase
import com.codingpit.muviss.feature.settings.domain.ObserveUpdateNoticeUseCase
import com.codingpit.muviss.feature.settings.domain.UpdateNoticeState
import com.codingpit.muviss.feature.settings.domain.UpdateNoticeStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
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
        override suspend fun setEnabled(enabled: Boolean) = Unit
        override suspend fun recordAttempt(checkedAtEpochMs: Long) = Unit
        override suspend fun recordLatestVersion(version: String) = Unit
        override suspend fun dismissBanner(version: String) = state.update { it.copy(dismissedVersion = version) }
    }

    private fun viewModel(store: FakeStore, platformCanCheck: Boolean) = UpdateBannerViewModel(
        ObserveUpdateNoticeUseCase(store, AppVersion("1.0.0", 1)),
        DismissUpdateBannerUseCase(store),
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

        vm.dismiss()
        assertNull(vm.version.first())

        store.state.update { it.copy(latestVersion = "2.1.0") }
        assertEquals("2.1.0", vm.version.first())
    }

    @Test
    fun a_dismissed_version_stays_dismissed_on_the_next_launch() = runTest {
        val store = FakeStore(UpdateNoticeState(enabled = true, latestVersion = "2.0.0"))
        viewModel(store, platformCanCheck = true).dismiss()

        val relaunched = viewModel(store, platformCanCheck = true)

        assertNull(relaunched.version.first())
    }

    @Test
    fun an_older_or_equal_version_never_shows() = runTest {
        val vm = viewModel(FakeStore(UpdateNoticeState(enabled = true, latestVersion = "1.0.0")), platformCanCheck = true)

        assertNull(vm.version.first())
    }
}
