package com.codingpit.muviss.feature.settings.ui

import com.codingpit.muviss.feature.settings.ui.generated.resources.Res
import com.codingpit.muviss.feature.settings.ui.generated.resources.notifications_note_desktop
import com.codingpit.muviss.feature.settings.ui.generated.resources.notifications_note_windows
import org.jetbrains.compose.resources.StringResource

/**
 * Desktop checks on a timer while a window is open. On macOS and Linux an OS schedule also
 * covers the time it is closed (ADR 0042), and the copy says that turning the switch on is what
 * registers it. Windows has no schedule, so its note promises only the open window.
 */
actual val notificationsSupportNote: StringResource =
    if (System.getProperty("os.name").orEmpty().startsWith("Windows")) Res.string.notifications_note_windows else Res.string.notifications_note_desktop
