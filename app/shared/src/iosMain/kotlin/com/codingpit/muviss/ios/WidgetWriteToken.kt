package com.codingpit.muviss.ios

import com.codingpit.muviss.core.database.MUVISS_APP_GROUP
import platform.Foundation.NSUUID
import platform.Foundation.NSUserDefaults

/**
 * "The widget wrote the database", as a value in the App Group's defaults that changes on every such write.
 *
 * A changing token rather than a flag the app clears: clearing it could race with the extension's next write,
 * and the app only needs to know whether the value moved since it last looked. It is separate from
 * [WidgetUndoMarker], which an undo and any app write remove.
 */
class WidgetWriteToken(private val defaults: NSUserDefaults?) {

    fun current(): String? = defaults?.stringForKey(KEY)

    /** Call after the write has committed, so a reader that sees the new value also sees the rows. */
    fun bump() {
        defaults?.setObject(NSUUID().UUIDString, forKey = KEY)
    }

    companion object {
        internal const val KEY = "widgetWriteToken"

        fun appGroup(): WidgetWriteToken = WidgetWriteToken(WidgetUndoMarker.openSuite(MUVISS_APP_GROUP))
    }
}

/**
 * Calls [onExternalWrite] when [token] has moved since the last [check]. The value found at construction counts
 * as seen: nothing has been queried yet, so the first queries read those writes anyway.
 */
class WidgetWriteWatcher(private val token: WidgetWriteToken, private val onExternalWrite: () -> Unit) {

    private var seen: String? = token.current()

    fun check() {
        val now = token.current()
        if (now == seen) return
        seen = now
        onExternalWrite()
    }
}
