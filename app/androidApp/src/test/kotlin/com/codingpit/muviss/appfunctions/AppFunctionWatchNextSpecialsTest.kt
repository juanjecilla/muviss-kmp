package com.codingpit.muviss.appfunctions

import com.codingpit.muviss.core.common.AppClock
import com.codingpit.muviss.core.common.erase.EraseGeneration
import com.codingpit.muviss.core.network.MetadataProviderRegistry
import com.codingpit.muviss.feature.collection.api.CollectionApi
import com.codingpit.muviss.feature.progress.api.ProgressApi
import com.codingpit.muviss.feature.progress.api.WatchNextItem
import com.codingpit.muviss.models.Episode
import com.codingpit.muviss.models.EpisodeId
import com.codingpit.muviss.models.MediaId
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** #1459: the assistant's watch-next list. The "Include in assistant list" switch decides whether specials-left titles are in it. */
class AppFunctionWatchNextSpecialsTest {

    private val regular = MediaId.tmdbTv("1399")
    private val specialsOnly = MediaId.tmdbTv("4242")

    private val regularItem = WatchNextItem(
        mediaId = regular,
        title = "Game of Thrones",
        posterUrl = null,
        nextEpisode = Episode(id = EpisodeId(regular, 1, 2), seasonNumber = 1, episodeNumber = 2, name = "The Kingsroad", airDateEpochDay = 1),
        seenCount = 1,
        airedCount = 10,
        catalogLoaded = true,
    )

    private val specialsLeftItem = WatchNextItem(
        mediaId = specialsOnly,
        title = "Doctor Who",
        posterUrl = null,
        nextEpisode = null,
        seenCount = 4,
        airedCount = 5,
        catalogLoaded = true,
    )

    private fun library(assistant: Boolean): AppFunctionLibrary = AppFunctionLibrary(
        progress = object : ProgressApi by unusedApi(ProgressApi::class.java) {
            override fun observeWatchNext() = flowOf(listOf(regularItem, specialsLeftItem))
        },
        collection = unusedApi(CollectionApi::class.java),
        providers = MetadataProviderRegistry(emptyList()),
        clock = unusedClock(),
        specialsLeftInAssistant = MutableStateFlow(assistant),
    )

    private fun unusedClock(): AppClock = unusedApi(AppClock::class.java)

    @Test
    fun the_switch_off_leaves_specials_left_titles_out_as_before() = runTest {
        val entries = library(assistant = false).watchNext()

        assertEquals(listOf("tmdb:tv:1399"), entries.map { it.mediaId })
    }

    /** #2008's family: an erase that lands while the rows are read turns the switch off; the rebuilt rows must not get the old opt-in. */
    @Test
    fun a_switch_turned_off_during_the_read_keeps_specials_left_titles_out() = runTest {
        val assistant = MutableStateFlow(true)
        val library = AppFunctionLibrary(
            progress = object : ProgressApi by unusedApi(ProgressApi::class.java) {
                override fun observeWatchNext() = flow {
                    assistant.value = false
                    emit(listOf(regularItem, specialsLeftItem))
                }
            },
            collection = unusedApi(CollectionApi::class.java),
            providers = MetadataProviderRegistry(emptyList()),
            clock = unusedClock(),
            specialsLeftInAssistant = assistant,
        )

        assertEquals(listOf("tmdb:tv:1399"), library.watchNext().map { it.mediaId })
    }

    /** #2008: a read that began before Delete all data must not return its specials-only rows once the switch is on again. */
    @Test
    fun a_request_begun_before_an_erase_drops_its_specials_left_rows_after_a_new_opt_in() = runTest {
        val erasures = EraseGeneration()
        val assistant = MutableStateFlow(true)
        val library = AppFunctionLibrary(
            progress = object : ProgressApi by unusedApi(ProgressApi::class.java) {
                override fun observeWatchNext() = flow {
                    // The erase begins during the read; the person turns the switch on again after it.
                    erasures.begin()
                    assistant.value = true
                    emit(listOf(regularItem, specialsLeftItem))
                }
            },
            collection = unusedApi(CollectionApi::class.java),
            providers = MetadataProviderRegistry(emptyList()),
            clock = unusedClock(),
            specialsLeftInAssistant = assistant,
            erasures = erasures,
        )

        assertEquals(listOf("tmdb:tv:1399"), library.watchNext().map { it.mediaId })
    }

    @Test
    fun the_switch_on_includes_a_specials_left_title_and_marks_it() = runTest {
        val entries = library(assistant = true).watchNext()

        assertEquals(listOf("tmdb:tv:1399", "tmdb:tv:4242"), entries.map { it.mediaId })
        val specials = entries.single { it.mediaId == "tmdb:tv:4242" }
        assertNull(specials.nextEpisodeId)
        assertTrue(specials.specialsLeft)
        assertFalse(entries.single { it.mediaId == "tmdb:tv:1399" }.specialsLeft)
    }
}
