package com.codingpit.muviss.feature.settings.ui

import com.codingpit.muviss.feature.settings.ui.generated.resources.Res
import com.codingpit.muviss.feature.settings.ui.generated.resources.notifications_note_desktop
import org.jetbrains.compose.resources.StringResource

/**
 * Desktop checks on a timer while a window is open, and from an OS schedule while
 * it is closed (ADR 0042). The copy says that turning the switch on is what
 * registers the schedule.
 */
actual val notificationsSupportNote: StringResource = Res.string.notifications_note_desktop
