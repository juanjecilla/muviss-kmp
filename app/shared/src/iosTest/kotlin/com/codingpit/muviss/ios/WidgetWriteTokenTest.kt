package com.codingpit.muviss.ios

import platform.Foundation.NSUUID
import kotlin.test.Test
import kotlin.test.assertEquals

class WidgetWriteTokenTest {

    private val suite = "muviss.test.${NSUUID().UUIDString()}"

    /** Two instances over one suite, as the app and the extension hold them. */
    private fun token() = WidgetWriteToken(WidgetUndoMarker.openSuite(suite))

    @Test
    fun each_widget_write_is_reported_once() {
        var reports = 0
        val watcher = WidgetWriteWatcher(token()) { reports++ }

        watcher.check()
        assertEquals(0, reports)

        token().bump()
        watcher.check()
        watcher.check()
        assertEquals(1, reports)

        token().bump()
        watcher.check()
        assertEquals(2, reports)
    }

    @Test
    fun a_write_made_before_the_app_started_is_not_reported() {
        token().bump()
        var reports = 0

        WidgetWriteWatcher(token()) { reports++ }.check()

        assertEquals(0, reports)
    }
}
