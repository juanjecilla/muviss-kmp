package com.codingpit.muviss.core.common.widget

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

private class CountingRefresher : WidgetRefresher {
    var refreshes = 0
        private set

    var redraws = 0
        private set

    override suspend fun refresh() {
        refreshes++
    }

    override suspend fun redraw() {
        redraws++
    }
}

class WidgetRefresherTest {

    @Test
    fun refresh_runs_after_a_committed_write() = runTest {
        val refresher = CountingRefresher()

        val result = refresher.refreshingAfter(EmptyCoroutineContext) { 7 }

        assertEquals(7, result)
        assertEquals(1, refresher.refreshes)
    }

    @Test
    fun a_failed_write_does_not_refresh() = runTest {
        val refresher = CountingRefresher()

        assertFailsWith<IllegalStateException> {
            refresher.refreshingAfter(EmptyCoroutineContext) { error("rolled back") }
        }

        assertEquals(0, refresher.refreshes)
    }

    @Test
    fun a_write_inside_an_open_transaction_does_not_refresh() = runTest {
        val refresher = CountingRefresher()

        withContext(OpenTransaction()) {
            refresher.refreshingAfter(EmptyCoroutineContext) { 1 }
        }

        assertEquals(0, refresher.refreshes)
    }

    /**
     * The write commits, then the caller is cancelled before the result is handed back (#1375). The refresh is what
     * puts the change on the home screen, so it must still run, and the caller still ends cancelled.
     */
    @Test
    fun a_caller_cancelled_after_the_commit_still_refreshes_the_widgets() = runTest {
        val refresher = CountingRefresher()

        val caller = launch {
            refresher.refreshingAfter<String>(EmptyCoroutineContext) {
                currentCoroutineContext().job.cancel()
                "committed"
            }
        }
        caller.join()

        assertTrue(caller.isCancelled, "the cancelled caller does not get its result back")
        assertEquals(1, refresher.refreshes, "the committed write has to reach the widgets anyway")
    }

    /** A preference write redraws and leaves a pending widget Undo alone (#1976). */
    @Test
    fun redrawingAfter_redraws_and_does_not_refresh() = runTest {
        val refresher = CountingRefresher()

        refresher.redrawingAfter(EmptyCoroutineContext) { 1 }

        assertEquals(1, refresher.redraws)
        assertEquals(0, refresher.refreshes)
    }

    @Test
    fun the_process_wide_refresher_forwards_a_redraw_to_the_installed_one() = runTest {
        val refresher = CountingRefresher()
        AppWidgets.install(refresher)
        try {
            AppWidgets.redraw()
        } finally {
            AppWidgets.reset()
        }

        assertEquals(1, refresher.redraws)
        assertEquals(0, refresher.refreshes)
    }
}
