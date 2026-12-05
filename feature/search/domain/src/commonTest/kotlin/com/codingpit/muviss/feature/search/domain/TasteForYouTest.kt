package com.codingpit.muviss.feature.search.domain

import com.codingpit.muviss.models.GenreKey
import com.codingpit.muviss.models.MediaType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** #406: the taste picks fill the room the library leaves, and ask for nothing when it has enough seeds. */
class TasteForYouTest {

    private val action = GenreKey(MediaType.MOVIE, "28")
    private val drama = GenreKey(MediaType.MOVIE, "18")
    private val comedy = GenreKey(MediaType.TV, "35")

    @Test
    fun a_library_with_enough_seeds_asks_for_no_taste_pick() {
        assertEquals(emptyList(), TasteForYou.genresToAsk(TasteForYou.MIN_SEEDS, listOf(action, drama)))
        assertEquals(emptyList(), TasteForYou.genresToAsk(TasteForYou.MIN_SEEDS + 2, listOf(action)))
    }

    @Test
    fun a_profile_that_likes_no_genre_asks_for_nothing() {
        assertEquals(emptyList(), TasteForYou.genresToAsk(0, emptyList()))
    }

    @Test
    fun an_empty_library_asks_for_the_first_two_liked_genres() {
        assertEquals(listOf(action, drama), TasteForYou.genresToAsk(0, listOf(action, drama, comedy)))
    }

    @Test
    fun the_room_left_under_the_threshold_caps_the_genres_so_the_requests_stay_at_the_threshold() {
        assertEquals(listOf(action), TasteForYou.genresToAsk(2, listOf(action, drama)))
        assertEquals(listOf(action, drama), TasteForYou.genresToAsk(1, listOf(action, drama, comedy)))
    }

    @Test
    fun a_repeated_genre_is_asked_once_and_the_order_is_kept() {
        assertEquals(listOf(drama, action), TasteForYou.genresToAsk(0, listOf(drama, drama, action)))
    }

    @Test
    fun a_taste_value_parses_to_its_genre_key() {
        assertEquals(action, TasteForYou.genreKeyOf("movie:28"))
        assertEquals(comedy, TasteForYou.genreKeyOf("tv:35"))
    }

    @Test
    fun a_value_that_is_not_a_genre_key_parses_to_null() {
        assertNull(TasteForYou.genreKeyOf("28"))
        assertNull(TasteForYou.genreKeyOf("book:28"))
        assertNull(TasteForYou.genreKeyOf("movie:"))
    }
}
