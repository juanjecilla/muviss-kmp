package com.codingpit.muviss.core.designsystem.genre

import com.codingpit.muviss.core.designsystem.text.UiText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class GenreNamesTest {

    @Test
    fun a_genre_in_the_table_is_a_localized_string_whatever_name_tmdb_sent() {
        // TMDB's es-ES list leaves "Sci-Fi & Fantasy" in English; the table renders the app's own wording instead.
        assertIs<UiText.Resource>(genreName("10765", "Sci-Fi & Fantasy"))
    }

    @Test
    fun a_genre_outside_the_table_keeps_the_name_tmdb_sent() {
        assertEquals(UiText.Raw("Some New Genre"), genreName("99999", "Some New Genre"))
    }
}
