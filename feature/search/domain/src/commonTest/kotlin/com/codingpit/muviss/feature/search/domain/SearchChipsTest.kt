package com.codingpit.muviss.feature.search.domain

import com.codingpit.muviss.core.common.epochDayOfCivil
import com.codingpit.muviss.models.Company
import com.codingpit.muviss.models.Genre
import com.codingpit.muviss.models.GenreKey
import com.codingpit.muviss.models.Keyword
import com.codingpit.muviss.models.MediaType
import com.codingpit.muviss.models.MutedGenres
import com.codingpit.muviss.models.PersonId
import com.codingpit.muviss.models.PersonSummary
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What a set of chips asks for (EPIC 55). */
class SearchChipsTest {

    private val greta = PersonSummary(PersonId.tmdb("45400"), "Greta Gerwig")
    private val saoirse = PersonSummary(PersonId.tmdb("36592"), "Saoirse Ronan")
    private val a24 = Company(41077, "A24", "US")
    private val drama = Genre("18", "Drama")
    private val action = Genre("28", "Action")

    private fun SearchChips.discover(services: Set<Int> = setOf(8), muted: MutedGenres = MutedGenres.NONE) = assertIs<ChipPlan.Discover>(plan(services, muted)).filters

    @Test
    fun no_chips_browse_films_with_no_filter() {
        val plan = assertIs<ChipPlan.Discover>(SearchChips().plan(setOf(8), MutedGenres.NONE))

        assertEquals(MediaType.MOVIE to ChipFilters(), plan.type to plan.filters)
    }

    @Test
    fun every_chip_reaches_the_query() {
        val filters = SearchChips(decade = Decade(1990), minRating = 7, language = "ja", onMyServices = true)
            .plus(greta).plus(saoirse).plus(Keyword(4379, "time travel")).plus(a24).toggle(drama)
            .discover()

        assertEquals(
            ChipFilters(
                genreIds = setOf("18"),
                personIds = setOf(greta.id, saoirse.id),
                keywordIds = setOf(4379),
                studioIds = setOf(41077),
                originalLanguage = "ja",
                releasedOnOrAfterEpochDay = epochDayOfCivil(1990, 1, 1),
                releasedOnOrBeforeEpochDay = epochDayOfCivil(1999, 12, 31),
                minRating = 7,
                minVoteCount = SearchChips.MIN_VOTES,
                services = setOf(8),
            ),
            filters,
        )
    }

    @Test
    fun services_are_sent_only_with_their_chip() {
        assertEquals(emptySet(), SearchChips().discover(services = setOf(8)).services)
    }

    @Test
    fun the_same_entity_twice_is_one_chip_and_a_genre_toggles() {
        assertEquals(listOf(greta), SearchChips().plus(greta).plus(greta.copy(name = "G. Gerwig")).people)
        assertEquals(emptyList(), SearchChips().toggle(drama).toggle(drama).genres)
    }

    @Test
    fun shows_with_a_person_come_from_their_filmography() {
        val chips = SearchChips(type = MediaType.TV, decade = Decade(2010), minRating = 6).plus(greta).plus(a24).toggle(drama)

        assertTrue(chips.fromFilmography)
        assertEquals(
            ChipPlan.PeoplesShows(listOf(greta.id), setOf("18"), Decade(2010), 6, SearchChips.MIN_VOTES, MutedGenres.NONE),
            chips.plan(setOf(8), MutedGenres.NONE),
        )
        assertFalse(chips.copy(type = MediaType.MOVIE).fromFilmography)
        assertFalse(chips.copy(people = emptyList()).fromFilmography)
    }

    @Test
    fun a_chosen_genre_is_never_muted_and_the_others_stay_muted() {
        val muted = MutedGenres(setOf(GenreKey(MediaType.MOVIE, "18"), GenreKey(MediaType.MOVIE, "28"), GenreKey(MediaType.MOVIE, "99"), GenreKey(MediaType.TV, "10767")))

        val filters = SearchChips().toggle(drama).toggle(action).discover(muted = muted)

        assertEquals(setOf("18", "28") to setOf("99"), filters.genreIds to filters.excludedGenreIds)
    }

    @Test
    fun switching_type_keeps_the_genres_that_type_has_and_every_other_chip() {
        val films = SearchChips(language = "ja").plus(Keyword(1, "noir")).toggle(drama).toggle(action)

        val shows = films.over(MediaType.TV, offered = listOf(Genre("10759", "Action & Adventure"), drama))

        assertEquals(films.copy(type = MediaType.TV, genres = listOf(drama)), shows)
        assertEquals(films, films.over(MediaType.MOVIE, offered = emptyList()))
    }

    @Test
    fun a_studio_alone_can_open_its_page_whatever_the_fixed_chips() {
        val chips = SearchChips(decade = Decade(2010)).plus(a24).toggle(drama)

        assertEquals(a24, chips.onlyStudio)
        assertNull(chips.plus(greta).onlyStudio)
        assertNull(chips.plus(Keyword(1, "noir")).onlyStudio)
        assertNull(chips.plus(Company(2, "Neon")).onlyStudio)
    }

    @Test
    fun decades_start_at_the_current_one() {
        val decades = Decade.upTo(2026)

        assertEquals(Decade(2020) to Decade(1920), decades.first() to decades.last())
    }
}
