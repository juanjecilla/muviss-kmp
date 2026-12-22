package com.codingpit.muviss

/**
 * The steps of one background new-episode refresh, shared by Android's `NewEpisodesWorker` and iOS's
 * `IosBackgroundRefresh`. A process started for it has only just started Koin, so [awaitLocale] comes before anything
 * that asks TMDB, [sync] included: a pull re-fetches the titles it touched.
 *
 * [refreshCatalogs] runs whatever [notificationsEnabled] says (EPIC 22: the widget needs current episode catalogs).
 * The result is a failure when reading the notification setting or looking for new episodes failed.
 */
suspend fun <T> runBackgroundEpisodeRefresh(
    awaitLocale: suspend () -> Unit,
    refreshCatalogs: suspend () -> Unit,
    notificationsEnabled: suspend () -> Boolean,
    findNewEpisodes: suspend () -> List<T>,
    sync: suspend () -> Unit = {},
): Result<List<T>> {
    // Caught like the other steps, so iOS still schedules the next run when it is cancelled while waiting.
    runCatching { awaitLocale() }
    runCatching { sync() }
    runCatching { refreshCatalogs() }
    return runCatching { if (notificationsEnabled()) findNewEpisodes() else emptyList() }
}
