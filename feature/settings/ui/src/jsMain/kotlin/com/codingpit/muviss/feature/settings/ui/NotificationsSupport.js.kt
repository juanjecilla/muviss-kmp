package com.codingpit.muviss.feature.settings.ui

import com.codingpit.muviss.feature.settings.ui.generated.resources.Res
import com.codingpit.muviss.feature.settings.ui.generated.resources.notifications_note_web
import org.jetbrains.compose.resources.StringResource

/** The web build has no notifier at all; the preference is stored and unused. */
actual fun notificationsSupportNote(ownTmdbKey: Boolean): StringResource = Res.string.notifications_note_web
