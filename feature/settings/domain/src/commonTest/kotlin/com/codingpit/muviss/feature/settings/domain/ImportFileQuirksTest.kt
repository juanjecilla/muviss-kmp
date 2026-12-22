package com.codingpit.muviss.feature.settings.domain

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Files as spreadsheets and other trackers really write them (#1670, #1671). */
class ImportFileQuirksTest {

    private val bom = "\uFEFF"

    @Test
    fun a_byte_order_mark_does_not_hide_the_format() {
        assertEquals(ImportSource.GENERIC_CSV, ImportFormatDetector.detect("${bom}title,type\nDune,movie\n"))
        assertEquals(ImportSource.TRAKT, ImportFormatDetector.detect("$bom[]"))
        assertTrue(ImportFormatDetector.isMuvissBackup("$bom{\"exportedAtEpochMs\":0}"))
    }

    @Test
    fun a_byte_order_mark_does_not_lose_the_first_column() {
        val generic = GenericCsvImportParser().parse("${bom}title,type\nDune,movie\n")
        val tvTime = TvTimeImportParser().parse("${bom}series_name,season_number,episode_number\nSeverance,1,1\n")

        assertEquals(1, generic.titles.size)
        assertEquals(1, tvTime.titles.size)
    }

    @Test
    fun a_byte_order_mark_does_not_break_a_trakt_export() {
        val json = """$bom[{"watched_at":"2020-01-01T00:00:00.000Z","type":"movie","movie":{"title":"Dune","ids":{"tmdb":438631}}}]"""

        assertEquals(1, TraktImportParser().parse(json).titles.size)
    }

    @Test
    fun a_rating_outside_one_to_ten_is_dropped() {
        for (rating in listOf("0", "11", "-3")) {
            val generic = GenericCsvImportParser().parse("title,type,rating\nDune,movie,$rating\n")
            val tvTime = TvTimeImportParser().parse("movie_name,rating\nDune,$rating\n")

            assertNull(generic.titles.single().rating, "generic $rating")
            assertNull(tvTime.titles.single().rating, "tv time $rating")
        }
    }

    @Test
    fun a_dropped_rating_does_not_hide_a_valid_one_on_a_later_row() {
        val payload = GenericCsvImportParser().parse("title,type,tmdb_id,rating\nDune,movie,1,0\nDune,movie,1,7\n")

        assertEquals(7, payload.titles.single().rating)
    }

    @Test
    fun a_blank_watched_cell_leaves_a_movie_unwatched() {
        val payload = GenericCsvImportParser().parse("title,type,watched\nDune,movie,\n")

        assertFalse(payload.titles.single().watched)
    }

    @Test
    fun a_blank_watched_cell_on_an_episode_row_still_ticks_the_episode() {
        val payload = GenericCsvImportParser().parse("title,type,watched,season,episode\nThe Bear,tv,,1,1\n")

        assertEquals(listOf(ImportedEpisode(1, 1)), payload.titles.single().episodes)
    }

    @Test
    fun a_movie_in_a_file_without_a_watched_column_is_not_watched() {
        val payload = GenericCsvImportParser().parse("title,type\nDune,movie\n")

        assertFalse(payload.titles.single().watched)
    }

    @Test
    fun an_episode_row_in_a_file_without_a_watched_column_still_ticks_the_episode() {
        val payload = GenericCsvImportParser().parse("title,type,season,episode\nThe Bear,tv,1,1\n")

        assertEquals(listOf(ImportedEpisode(1, 1)), payload.titles.single().episodes)
    }
}
