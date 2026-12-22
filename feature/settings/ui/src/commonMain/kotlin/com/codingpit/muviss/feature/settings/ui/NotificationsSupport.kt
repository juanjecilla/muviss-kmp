package com.codingpit.muviss.feature.settings.ui

import org.jetbrains.compose.resources.StringResource

/**
 * What the Settings notifications row can honestly promise on this platform.
 *
 * The row used to read "coming soon" everywhere, which was wrong in both
 * directions at once: Android has posted new-episode notifications since EPIC 5
 * and iOS since EPIC 11, while desktop and web rendered a live switch that
 * persisted a preference nothing on those platforms ever read.
 *
 * The difference is not cosmetic, so the copy carries it. Android and iOS
 * schedule real background work (WorkManager, `BGTaskScheduler`) and notify
 * with the app shut; macOS and Linux do it through an OS schedule registered when
 * the switch is turned on (ADR 0042); Windows only checks while a window is open; the web build has no notifier
 * at all.
 *
 * [ownTmdbKey]: the person uses their own TMDB key. The desktop schedule never reads it (ADR 0042), so it checks
 * nothing for them and the copy must not promise that it does (#1803).
 */
expect fun notificationsSupportNote(ownTmdbKey: Boolean): StringResource
