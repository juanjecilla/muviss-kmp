package com.codingpit.muviss.feature.nextpick.data

import com.codingpit.muviss.feature.collection.api.CollectionSummary
import com.codingpit.muviss.models.Genre
import com.codingpit.muviss.models.MediaId
import com.codingpit.muviss.models.MediaType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Maps the genre *names* a library snapshot stores back to TMDB ids (#547, ADR 0031, ADR 0032), so Muted
 * Genres and mood matching reach library titles. This is the fallback for a row without stored ids (#565):
 * one added before the column, or one a sync pull or a backup restore created, whose ids are not trusted (#1975).
 * A title added or refreshed on this device carries its ids (`collectionEntry.genreIds`) and skips this mapping.
 *
 * Lookup order per [MediaType], first hit wins:
 * 1. the live catalogue in the current language, when the device is online. Memoised per language and
 *    type for the life of the process; a failed fetch is not memoised, so the next pick retries, and
 *    neither is one the language changed under. The fetch is bounded by [LIVE_LOOKUP_TIMEOUT].
 * 2. [BundledGenreNames], en-US and es-ES, which need no network at all.
 *
 * Matching trims and ignores case. A name in neither list maps to nothing and is dropped: the title is
 * still offered, it just cannot be muted or matched by genre. A failed live fetch never fails the caller.
 */
internal class LibraryGenreIds(
    private val liveCatalogue: suspend (MediaType) -> List<Genre>,
    private val language: () -> String,
    private val liveTimeout: Duration = LIVE_LOOKUP_TIMEOUT,
) {
    private val mutex = Mutex()
    private val fetched = mutableMapOf<Pair<String, MediaType>, List<Genre>>()

    /** The name index for [type]. Offline it reads only the bundled names, so it never waits on a timeout. */
    suspend fun index(type: MediaType, online: Boolean): GenreNameIndex {
        val live = if (online) liveFor(type) else emptyList()
        return GenreNameIndex(live + BundledGenreNames.genres(type))
    }

    private suspend fun liveFor(type: MediaType): List<Genre> {
        val key = language() to type
        mutex.withLock { fetched[key]?.let { return it } }
        // Online is not answering: a slow TMDB must not hold a pick (even a "my list" one) behind a genre list
        // the bundled names already cover. A timed-out fetch is not memoised, like a failed one.
        val genres = runCatching { withTimeoutOrNull(liveTimeout) { liveCatalogue(type) } }
            .onFailure { if (it is CancellationException) throw it }
            .getOrNull()
            ?: return emptyList()
        // The catalogue request reads the locale itself, so a language change mid-fetch returns the new
        // language's names. Use them for this pick, but never store them under the old language's key.
        if (language() == key.first) mutex.withLock { fetched[key] = genres }
        return genres
    }
}

/**
 * The TMDB genre ids of each library title in [summaries] (#565). A row that carries its ids (written on add, or backfilled
 * by a refresh) is used as stored: no lookup, no network, and no language involved. Only a row without them is mapped from
 * its names through [LibraryGenreIds], and a name index is built only for a type that has such a row.
 */
internal suspend fun List<CollectionSummary>.genreIdsByTitle(
    genreIds: LibraryGenreIds,
    online: Boolean,
): Map<MediaId, List<String>> {
    val indexes = mutableMapOf<MediaType, GenreNameIndex>()
    return associate { summary ->
        summary.mediaId to summary.genreIds.ifEmpty {
            indexes.getOrPut(summary.mediaId.type) { genreIds.index(summary.mediaId.type, online) }.idsOf(summary.genres)
        }
    }
}

/** How long a pick waits for the live genre list before using the bundled names alone. */
internal val LIVE_LOOKUP_TIMEOUT: Duration = 3.seconds

/** Genre names of one type, in lookup order. Built once per pick, then asked per candidate. */
internal class GenreNameIndex(genres: List<Genre>) {
    private val idByName: Map<String, String> = buildMap {
        genres.forEach { genre ->
            val name = normalizeGenreName(genre.name)
            if (name !in this) put(name, genre.id)
        }
    }

    /** The TMDB ids of [names], in order, dropping any name that maps to nothing. */
    fun idsOf(names: List<String>): List<String> = names.mapNotNull { idByName[normalizeGenreName(it)] }.distinct()
}

private fun normalizeGenreName(name: String): String = name.trim().lowercase()
