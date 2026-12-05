package com.codingpit.muviss.feature.nextpick.data

import com.codingpit.muviss.feature.collection.api.CollectionSummary
import com.codingpit.muviss.feature.nextpick.api.PickCriteria
import com.codingpit.muviss.feature.nextpick.domain.PickContext
import com.codingpit.muviss.models.Genre
import com.codingpit.muviss.models.GenreKey
import com.codingpit.muviss.models.MediaId
import com.codingpit.muviss.models.MediaType
import com.codingpit.muviss.models.MutedGenres
import com.codingpit.muviss.models.SourceId
import com.codingpit.muviss.models.WatchStatus
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * #565: a library row carries its TMDB genre ids, so Muted Genres and mood matching no longer depend on the language the
 * names were stored in. These tests pin the three cases: ids stored (any language, no lookup), no ids on an older row
 * (the names map, per language, exactly as before), and no ids and no known name (the title is offered, not matched).
 */
class LibraryStoredGenreIdsTest {

    private fun row(id: String, title: String, genres: List<String>, genreIds: List<String> = emptyList()) = CollectionSummary(
        mediaId = MediaId(SourceId.TMDB, MediaType.MOVIE, id),
        title = title,
        posterUrl = null,
        status = WatchStatus.NOT_STARTED,
        genres = genres,
        genreIds = genreIds,
    )

    private val sciFiMuted = MutedGenres(setOf(GenreKey(MediaType.MOVIE, "878")))

    @Test
    fun stored_ids_mute_a_title_whatever_language_its_names_were_stored_in() = runTest {
        // A French device stored "Science-fiction". No bundled or live list knows that name, but the ids are on the row.
        val engine = libraryEngine(
            library = listOf(
                row("1", "Sci Fi Film", genres = listOf("Science-fiction"), genreIds = listOf("878")),
                row("2", "Drama Film", genres = listOf("Drama"), genreIds = listOf("18")),
            ),
            muted = sciFiMuted,
            language = "fr-FR",
            online = false,
        )

        val titles = engine.pick(PickCriteria(), PickContext(online = false)).picks.map { it.candidate.summary.title }

        assertEquals(listOf("Drama Film"), titles)
    }

    @Test
    fun stored_ids_are_the_candidates_genre_ids_and_no_lookup_is_made() = runTest {
        var asked = 0
        val engine = libraryEngine(
            library = listOf(row("1", "Sci Fi Film", genres = listOf("Renamed by TMDB"), genreIds = listOf("878", "9648"))),
            live = {
                asked++
                emptyList<Genre>()
            },
            language = "en-US",
        )

        val candidate = engine.pick(PickCriteria(), PickContext(online = true)).picks.single().candidate

        assertEquals(listOf("878", "9648"), candidate.summary.genreIds)
        assertEquals(0, asked, "a row that carries its ids never asks the live catalogue")
    }

    @Test
    fun an_older_row_without_ids_maps_by_name_in_english() = runTest {
        val engine = libraryEngine(
            library = listOf(
                row("1", "Sci Fi Film", genres = listOf("Science Fiction")),
                row("2", "Drama Film", genres = listOf("Drama")),
            ),
            muted = sciFiMuted,
            language = "en-US",
            online = false,
        )

        val titles = engine.pick(PickCriteria(), PickContext(online = false)).picks.map { it.candidate.summary.title }

        assertEquals(listOf("Drama Film"), titles)
    }

    @Test
    fun an_older_row_without_ids_maps_by_name_in_spanish() = runTest {
        val engine = libraryEngine(
            library = listOf(
                row("1", "Sci Fi Film", genres = listOf("Ciencia ficción")),
                row("2", "Drama Film", genres = listOf("Drama")),
            ),
            muted = sciFiMuted,
            language = "es-ES",
            online = false,
        )

        val titles = engine.pick(PickCriteria(), PickContext(online = false)).picks.map { it.candidate.summary.title }

        assertEquals(listOf("Drama Film"), titles)
    }

    @Test
    fun an_older_row_without_ids_in_a_language_outside_the_bundled_table_maps_through_the_live_catalogue_when_online() = runTest {
        val french: suspend (MediaType) -> List<Genre> = { listOf(Genre("878", "Science-fiction")) }
        val library = listOf(row("1", "Sci Fi Film", genres = listOf("Science-fiction")), row("2", "Drama Film", genres = listOf("Drame")))

        val online = libraryEngine(library, muted = sciFiMuted, live = french, language = "fr-FR", online = true)
            .pick(PickCriteria(), PickContext(online = true)).picks.map { it.candidate.summary.title }
        val offline = libraryEngine(library, muted = sciFiMuted, live = french, language = "fr-FR", online = false)
            .pick(PickCriteria(), PickContext(online = false)).picks.map { it.candidate.summary.title }

        assertEquals(listOf("Drama Film"), online)
        assertTrue("Sci Fi Film" in offline, "offline, a name no bundled list knows cannot be matched (the known limit #565 removes for new rows)")
    }
}
