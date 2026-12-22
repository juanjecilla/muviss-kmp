@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.codingpit.muviss.feature.settings.data

import com.codingpit.muviss.core.common.AppDispatchers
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

    @Test
    fun a_fresh_install_has_the_notice_off_and_nothing_recorded() = runTest {
        val store = SqlDelightUpdateNoticeStore(inMemoryDatabase().appSettingsQueries, dispatchers)
        val state = store.observe().first()
        assertFalse(state.enabled)
        assertNull(state.checkedAtEpochMs)
        assertNull(state.latestVersion)
    }

    @Test
    fun the_switch_and_the_last_check_persist_on_the_device() = runTest {
        val store = SqlDelightUpdateNoticeStore(inMemoryDatabase().appSettingsQueries, dispatchers)
        store.setEnabled(true)
        store.recordAttempt(1_000L)
        store.recordLatestVersion("1.7.0")
        val state = store.observe().first()
        assertTrue(state.enabled)
        assertEquals(1_000L, state.checkedAtEpochMs)
        assertEquals("1.7.0", state.latestVersion)
    }

    @Test
    fun a_failed_attempt_keeps_the_version_GitHub_gave_last_time() = runTest {
        val store = SqlDelightUpdateNoticeStore(inMemoryDatabase().appSettingsQueries, dispatchers)
        store.setEnabled(true)
        store.recordLatestVersion("1.7.0")
        store.recordAttempt(2_000L)
        val state = store.observe().first()
        assertEquals(2_000L, state.checkedAtEpochMs)
        assertEquals("1.7.0", state.latestVersion)
    }

    @Test
    fun a_dismissal_outlives_the_store_that_wrote_it_and_the_next_check() = runTest {
        val queries = inMemoryDatabase().appSettingsQueries
        SqlDelightUpdateNoticeStore(queries, dispatchers).dismissBanner("1.7.0")

        val store = SqlDelightUpdateNoticeStore(queries, dispatchers)
        store.recordAttempt(2_000L)
        store.recordLatestVersion("1.8.0")

        assertEquals("1.7.0", store.observe().first().dismissedVersion)
    }
}
