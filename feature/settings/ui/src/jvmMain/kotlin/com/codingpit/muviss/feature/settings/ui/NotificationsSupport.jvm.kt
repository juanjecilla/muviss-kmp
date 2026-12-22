package com.codingpit.muviss.feature.settings.ui

import com.codingpit.muviss.feature.settings.ui.generated.resources.Res
import com.codingpit.muviss.feature.settings.ui.generated.resources.notifications_note_desktop
import com.codingpit.muviss.feature.settings.ui.generated.resources.notifications_note_desktop_own_key
import com.codingpit.muviss.feature.settings.ui.generated.resources.notifications_note_windows
import org.jetbrains.compose.resources.StringResource

/**
 * Desktop checks on a timer while a window is open. On macOS and Linux an OS schedule also
 * covers the time it is closed (ADR 0042), and the copy says that turning the switch on is what
 * registers it. Windows has no schedule, so its note promises only the open window.
 */
actual fun notificationsSupportNote(ownTmdbKey: Boolean): StringResource = desktopNotificationsNote(System.getProperty("os.name").orEmpty(), ownTmdbKey)

internal fun desktopNotificationsNote(osName: String, ownTmdbKey: Boolean): StringResource = when {
    osName.startsWith("Windows") -> Res.string.notifications_note_windows
    ownTmdbKey -> Res.string.notifications_note_desktop_own_key
    else -> Res.string.notifications_note_desktop
}
