@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.codingpit.muviss.feature.settings.ui

import com.codingpit.muviss.core.common.AppVersion
import com.codingpit.muviss.feature.settings.domain.CheckForUpdatesUseCase
import com.codingpit.muviss.feature.settings.domain.LatestReleaseSource
import com.codingpit.muviss.feature.settings.domain.ObserveUpdateNoticeUseCase
import com.codingpit.muviss.feature.settings.domain.SetUpdateCheckEnabledUseCase
import com.codingpit.muviss.feature.settings.domain.UpdateNoticeState
import com.codingpit.muviss.feature.settings.domain.UpdateNoticeStore
import com.codingpit.muviss.feature.settings.domain.UpdateSwitchRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** #82: a write from another desktop process is not announced here, so opening Settings reads the row again. */
class UpdateNoticeViewModelTest {

    /** Each collection reads the row once and is never told of a change, like a write made by another process. */
    private class OtherProcessStore : UpdateNoticeStore {
        var row = UpdateNoticeState()
        var failNextRead = false
        var claimAttempts = 0

        // A local write is announced to the live collector; another process's write (assigning [row]) is not.
        private val local = MutableSharedFlow<Unit>(replay = 1).apply { tryEmit(Unit) }
        override fun observe(): Flow<UpdateNoticeState> = flow {
            if (failNextRead) {
                failNextRead = false
                error("database briefly unreadable")
            }
            emitAll(local.map { row })
        }
        override fun switchRequest() = UpdateSwitchRequest(erasures = 0L, atEpochMs = 0L)
        override suspend fun setEnabled(enabled: Boolean, request: UpdateSwitchRequest) {
            row = row.copy(enabled = enabled)
            local.emit(Unit)
        }
        override suspend fun claimAttempt(intervalMs: Long): Long? {
            claimAttempts++
            return null
        }
        override suspend fun isClaimCurrent(claim: Long) = false
        override suspend fun recordLatestVersion(claim: Long, version: String) = false
    }

    private val store = OtherProcessStore()
    private val source = object : LatestReleaseSource {
        override suspend fun latestStableVersion(): String? = null
    }

    @BeforeTest
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @AfterTest
    fun tearDown() = Dispatchers.resetMain()

    private fun viewModel() = UpdateNoticeViewModel(
        ObserveUpdateNoticeUseCase(store, AppVersion(versionName = "1.6.0", versionCode = 1)),
        SetUpdateCheckEnabledUseCase(store),
        CheckForUpdatesUseCase(store, source, supported = true),
    )

    @Test
    fun opening_Settings_shows_a_switch_another_process_turned_on() {
        val viewModel = viewModel()
        assertFalse(viewModel.state.value.enabled)
        store.row = UpdateNoticeState(enabled = true, latestVersion = "1.7.0")
        viewModel.onSettingsOpened()
        assertTrue(viewModel.state.value.enabled)
        assertEquals("1.7.0", viewModel.state.value.availableVersion)
    }

    @Test
    fun turning_the_switch_on_after_a_re_read_showed_another_process_Off_shows_On() {
        store.row = UpdateNoticeState(enabled = true)
        val viewModel = viewModel()
        assertTrue(viewModel.state.value.enabled)
        // Another process turns it off; opening Settings shows that, while the live collector last saw On.
        store.row = UpdateNoticeState(enabled = false)
        viewModel.onSettingsOpened()
        assertFalse(viewModel.state.value.enabled)
        viewModel.onToggled(true)
        assertTrue(viewModel.state.value.enabled)
    }

    @Test
    fun a_re_read_cannot_overwrite_a_newer_Off_from_the_live_observation() {
        store.row = UpdateNoticeState(enabled = true)
        val viewModel = viewModel()
        viewModel.onSettingsOpened()
        assertTrue(viewModel.state.value.enabled)
        viewModel.onToggled(false)
        assertFalse(viewModel.state.value.enabled)
        // A later re-read reads the row as it is now, after the Off.
        viewModel.onSettingsOpened()
        assertFalse(viewModel.state.value.enabled)
    }

    @Test
    fun a_failed_read_skips_that_check_and_the_next_resume_shows_the_row_and_checks() {
        val viewModel = viewModel()
        store.row = UpdateNoticeState(enabled = true, latestVersion = "1.7.0")
        store.failNextRead = true
        viewModel.onSettingsOpened()
        assertEquals(0, store.claimAttempts, "no check while the screen could not read the row")
        assertFalse(viewModel.state.value.enabled)

        viewModel.onSettingsOpened()
        assertTrue(viewModel.state.value.enabled)
        assertEquals("1.7.0", viewModel.state.value.availableVersion)
        assertEquals(1, store.claimAttempts)
    }
}
