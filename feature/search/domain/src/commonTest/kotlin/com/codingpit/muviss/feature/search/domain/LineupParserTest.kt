package com.codingpit.muviss.feature.search.domain

import com.codingpit.muviss.core.common.epochDayOfCivil
import com.codingpit.muviss.models.MediaId
import com.codingpit.muviss.models.MediaType
import com.codingpit.muviss.models.PersonId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LineupParserTest {

    private fun lineup(vararg shelves: String, version: Int = 1) = """{"schemaVersion":$version,"shelves":[${shelves.joinToString(",")}]}"""

    private fun shelf(source: String, id: String = "a", extra: String = "") = """{"id":"$id","category":"editorial","title":{"en":"A"},$extra"source":$source}"""

    private fun read(text: String, set: (String) -> String? = { null }): List<Shelf> = (LineupParser.parse(text, set) as? LineupResult.Readable)?.lineup?.shelves.orEmpty()

    private fun sourceOf(json: String, set: (String) -> String? = { null }): ShelfSource? = read(lineup(shelf(json)), set).singleOrNull()?.source

    private val builtin = """{"kind":"builtin","name":"popularTv"}"""

    @Test
    fun every_source_kind_is_read() {
        assertEquals(ShelfSource.Builtin(BuiltinShelf.POPULAR_TV), sourceOf(builtin))
        assertEquals(ShelfSource.Titles(listOf(MediaId.tmdbMovie("850"), MediaId.tmdbTv("1396"))), sourceOf("""{"kind":"titles","items":[{"mediaType":"movie","tmdbId":850},{"mediaType":"tv","tmdbId":1396}]}"""))
        assertEquals(ShelfSource.Person(PersonId.tmdb("6817"), PersonDepartment.DIRECTING), sourceOf("""{"kind":"person","personId":6817,"department":"Directing"}"""))
        assertEquals(ShelfSource.TmdbCollection(10), sourceOf("""{"kind":"tmdbCollection","id":10}"""))
        assertEquals(ShelfSource.TmdbList(1), sourceOf("""{"kind":"tmdbList","id":1}"""))
        assertEquals(ShelfSource.Chart(ShelfChart.ON_THE_AIR, MediaType.TV), sourceOf("""{"kind":"chart","chart":"on_the_air","mediaType":"tv"}"""))
        assertEquals(
            ShelfSource.Discover(
                MediaType.MOVIE,
                ShelfFilters(genreIds = setOf("27"), keywordIds = setOf(3335L), releasedOnOrBeforeEpochDay = epochDayOfCivil(1969, 12, 31), minVoteCount = 200, sort = ShelfSort.RATING),
            ),
            sourceOf("""{"kind":"discover","mediaType":"movie","filters":{"genreIds":["27"],"keywordIds":[3335],"releasedOnOrBefore":"1969-12-31","minVoteCount":200,"sort":"rating"}}"""),
        )
    }

    @Test
    fun a_shelf_this_build_cannot_show_is_skipped_and_the_rest_are_kept() {
        val unreadable = listOf(
            shelf("""{"kind":"peopleRow"}"""),
            shelf("""{"kind":"person"}"""),
            shelf("""{"kind":"person","personId":1,"department":"Catering"}"""),
            shelf("""{"kind":"chart","chart":"on_the_air","mediaType":"movie"}"""),
            shelf("""{"kind":"titles","setRef":"sets/missing.json"}"""),
            shelf("""{"kind":"titles","items":[{"mediaType":"movie","tmdbId":1}],"sort":"mood"}"""),
            shelf("""{"kind":"discover","mediaType":"movie","filters":{"castIds":[1]}}"""),
            shelf("""{"kind":"discover","mediaType":"movie","filters":{"releasedOnOrAfter":"soon"}}"""),
            shelf("""{"kind":"discover","mediaType":"movie","filters":{"keywordIds":["x"]}}"""),
            """{"id":"no-source","category":"editorial","title":{"en":"A"}}""",
            """{"category":"editorial","title":{"en":"A"},"source":$builtin}""",
            """{"id":"no-title","category":"editorial","source":{"kind":"tmdbList","id":1}}""",
            """{"id":"new-category","category":"mood","title":{"en":"A"},"source":$builtin}""",
            "7",
        )
        unreadable.forEach { bad ->
            assertEquals(listOf("still-renders"), read(lineup(bad, shelf(builtin, id = "still-renders"))).map { it.id }, bad)
        }
    }

    @Test
    fun a_date_that_does_not_exist_skips_the_shelf_and_never_opens_the_window() {
        listOf(
            """"activeFrom":"13-40","activeUntil":"14-01","yearly":true,""",
            """"activeFrom":"02-30","activeUntil":"03-01","yearly":true,""",
            """"activeFrom":"12-01","yearly":true,""",
            """"activeUntil":"2026-06-31",""",
            """"activeUntil":12,""",
        ).forEach { dates -> assertEquals(emptyList(), read(lineup(shelf(builtin, extra = dates))), dates) }
    }

    @Test
    fun company_and_network_filters_are_read_and_a_films_network_skips_the_shelf() {
        fun discover(type: String, filters: String) = sourceOf("""{"kind":"discover","mediaType":"$type","filters":{$filters}}""")

        assertEquals(ShelfFilters(companyIds = setOf(3)), (discover("movie", """"companyIds":[3]""") as ShelfSource.Discover).filters)
        assertEquals(ShelfFilters(networkIds = setOf(49)), (discover("tv", """"networkIds":[49]""") as ShelfSource.Discover).filters)
        assertNull(discover("movie", """"networkIds":[49]"""))
        assertNull(discover("movie", """"companyIds":[]"""))
        assertNull(discover("tv", """"networkIds":["HBO"]"""))
    }

    @Test
    fun a_shelf_with_a_filter_from_a_later_build_is_skipped_and_the_others_still_show() {
        val later = shelf("""{"kind":"discover","mediaType":"movie","filters":{"labelIds":[1]}}""", id = "later")

        assertEquals(listOf("a"), read(lineup(later, shelf("""{"kind":"tmdbList","id":1}"""))).map { it.id })
    }

    @Test
    fun only_a_shelf_that_is_the_whole_of_one_studio_has_a_studio_page() {
        fun studio(filters: ShelfFilters, type: MediaType = MediaType.TV) = ShelfSource.Discover(type, filters).studio

        assertEquals(Studio(3, MediaType.MOVIE, isNetwork = false), studio(ShelfFilters(companyIds = setOf(3), minVoteCount = 100, sort = ShelfSort.RATING), MediaType.MOVIE))
        assertEquals(Studio(49, MediaType.TV, isNetwork = true), studio(ShelfFilters(networkIds = setOf(49))))
        assertNull(studio(ShelfFilters(companyIds = setOf(3, 4))))
        assertNull(studio(ShelfFilters(companyIds = setOf(3), networkIds = setOf(49))))
        assertNull(studio(ShelfFilters(companyIds = setOf(3), genreIds = setOf("27"))))
        assertNull(studio(ShelfFilters()))
        assertNull(ShelfSource.TmdbList(1).studio)
    }

    @Test
    fun a_later_format_is_told_apart_from_a_file_that_is_no_lineup() {
        assertEquals(LineupResult.NewerFormat, LineupParser.parse(lineup(shelf(builtin), version = 2)))
        listOf("<html>", "{}", "[]", lineup(), """{"schemaVersion":"1","shelves":[]}""").forEach {
            assertEquals(LineupResult.Unreadable, LineupParser.parse(it), it)
        }
    }

    @Test
    fun a_repeated_id_keeps_the_first_shelf() {
        assertEquals(1, read(lineup(shelf(builtin), shelf("""{"kind":"tmdbList","id":1}"""))).size)
    }

    @Test
    fun a_set_fills_its_shelf_in_spine_order() {
        val set = """{"schemaVersion":1,"items":[{"mediaType":"movie","tmdbId":2,"spine":9},{"mediaType":"movie","tmdbId":3},{"mediaType":"movie","tmdbId":1,"spine":4}]}"""
        val text = """{"kind":"titles","setRef":"sets/criterion.json","sort":"spine"}"""

        assertEquals(ShelfSource.Titles(listOf("1", "2", "3").map(MediaId::tmdbMovie)), sourceOf(text) { path -> set.takeIf { path == "sets/criterion.json" } })
        assertEquals(setOf("sets/criterion.json"), LineupParser.setRefs(lineup(shelf(text))))
        assertTrue(LineupParser.isSet(set))
        assertFalse(LineupParser.isSet("<html>"))
    }

    @Test
    fun a_set_path_cannot_leave_the_lineups_directory() {
        listOf("../v1.json", "https://example.org/x.json", "sets/../../x.json", "/sets/x.json").forEach { path ->
            assertEquals(emptySet(), LineupParser.setRefs(lineup(shelf("""{"kind":"titles","setRef":"$path"}"""))), path)
        }
    }

    @Test
    fun the_source_key_changes_with_the_source_and_with_its_set() {
        fun key(id: Int) = read(lineup(shelf("""{"kind":"tmdbList","id":$id}"""))).single().sourceKey
        assertEquals(key(1), key(1))
        assertNotEquals(key(1), key(2))

        fun setKey(id: Int) = read(lineup(shelf("""{"kind":"titles","setRef":"sets/x.json"}"""))) { """{"schemaVersion":1,"items":[{"mediaType":"movie","tmdbId":$id}]}""" }.single().sourceKey
        assertNotEquals(setKey(1), setKey(2))
    }

    @Test
    fun a_title_falls_back_from_the_region_to_the_language_to_english() {
        val shelf = read(lineup("""{"id":"a","category":"editorial","title":{"en":"Classics","es":"Clásicos"},"source":$builtin}""")).single()

        assertEquals("Clásicos", shelf.title("es-MX"))
        assertEquals("Classics", shelf.title("fr-FR"))
        assertNull(shelf.copy(titles = emptyMap()).title("en-US"))
    }

    @Test
    fun a_yearly_window_can_wrap_the_year_end_and_holds_both_its_ends() {
        val newYear = read(lineup(shelf(builtin, extra = """"activeFrom":"12-28","activeUntil":"01-05","yearly":true,"""))).single()

        fun shown(year: Int, month: Int, day: Int) = newYear.isOnShow(epochDayOfCivil(year, month, day), "ES")
        assertEquals(listOf(false, true, true, true, false), listOf(shown(2026, 12, 27), shown(2026, 12, 28), shown(2026, 12, 31), shown(2027, 1, 5), shown(2027, 1, 6)))
    }

    @Test
    fun fixed_dates_hold_both_ends_and_may_be_open() {
        fun shown(dates: String, month: Int, day: Int) = read(lineup(shelf(builtin, extra = dates))).single().isOnShow(epochDayOfCivil(2026, month, day), "ES")
        val week = """"activeFrom":"2026-11-23","activeUntil":"2026-12-06","""

        assertEquals(listOf(false, true, true, false), listOf(shown(week, 11, 22), shown(week, 11, 23), shown(week, 12, 6), shown(week, 12, 7)))
        assertTrue(shown(""""activeFrom":"2026-11-23",""", 12, 31))
    }

    @Test
    fun a_region_limits_a_shelf_and_no_region_means_everywhere() {
        val us = read(lineup(shelf(builtin, extra = """"regions":["US","CA"],"""))).single()

        assertTrue(us.isOnShow(0, "CA"))
        assertFalse(us.isOnShow(0, "ES"))
        assertTrue(read(lineup(shelf(builtin))).single().isOnShow(0, "ES"))
    }
}
