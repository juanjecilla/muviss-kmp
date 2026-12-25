package com.codingpit.muviss.schedule

import com.codingpit.muviss.feature.collection.api.NewEpisodesResult
import com.codingpit.muviss.notifications.EpisodeNotification
import com.codingpit.muviss.notifications.newEpisodesNotification
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

/**
 * One scheduled run. A schedule left behind with notifications off does nothing at all, not even a refresh:
 * nobody is looking at this process.
 */
suspend fun headlessCheck(
    notificationsEnabled: Flow<Boolean>,
    awaitLocale: suspend () -> Unit,
    refresh: suspend () -> List<NewEpisodesResult>,
    notify: (EpisodeNotification) -> Unit,
    describe: suspend (List<NewEpisodesResult>) -> EpisodeNotification? = { newEpisodesNotification(it) },
) {
    if (!notificationsEnabled.first()) return
    awaitLocale()
    describe(refresh())?.let(notify)
}

/**
 * Off for someone using an Own TMDB Key: reading it would write to the OS key store (see
 * [headlessSecretsModule]), and refreshing with another credential in its place is not this run's call (ADR 0027).
 */
fun Flow<Boolean>.unlessOwnKey(ownKeyStored: () -> Boolean): Flow<Boolean> = map { it && !ownKeyStored() }
