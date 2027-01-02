package com.codingpit.muviss.feature.search.domain

import com.codingpit.muviss.models.GenreKey
import com.codingpit.muviss.models.MediaType

/**
 * The Taste Profile's share of Discover's "For you" (#406). Taste only fills a gap: when the library has fewer seeds
 * than [MIN_SEEDS] (the seed cap of `ForYouSeeding`), the liked genres add one popular page each, after the library's
 * own answers. A library with enough seeds never asks for a taste pick, so its list is the same with or without a profile.
 *
 * Pure, so the rule is unit-testable without a database or TMDB.
 */
object TasteForYou {
    /** Seeds at or above this count mean the library has enough signal, so no taste pick is asked. Matches `ForYouSeeding.DEFAULT_MAX_SEEDS`. */
    const val MIN_SEEDS = 3

    /** The most genres a refresh asks for at once. Below [MIN_SEEDS] it is also capped by the room left under [MIN_SEEDS]. */
    const val MAX_GENRES = 2

    /**
     * The liked genres to ask TMDB for, in the order given, duplicates dropped. Each one costs a request, so the count is
     * capped at [MAX_GENRES] and at the room the library leaves under [MIN_SEEDS]: the seed requests and the taste requests
     * together never exceed [MIN_SEEDS]. Empty when the library already has [MIN_SEEDS] seeds, or the profile likes no genre.
     */
    fun genresToAsk(seedCount: Int, liked: List<GenreKey>): List<GenreKey> {
        val room = MIN_SEEDS - seedCount
        if (room <= 0) return emptyList()
        return liked.distinct().take(minOf(MAX_GENRES, room))
    }

    /**
     * The genre a Taste Profile item value stands for: `movie:28` or `tv:18`. Null for anything else.
     * Mirrors `TasteRules.genreKeyOf` in `:feature:settings:domain`, which this feature may not depend on.
     */
    fun genreKeyOf(value: String): GenreKey? {
        val type = MediaType.entries.firstOrNull { it.wireName == value.substringBefore(':', "") } ?: return null
        val id = value.substringAfter(':', "")
        return if (id.isEmpty()) null else GenreKey(type, id)
    }
}
