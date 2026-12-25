package com.codingpit.muviss.schedule

import com.codingpit.muviss.feature.collection.api.NewEpisodesResult
import com.codingpit.muviss.models.MediaId
import com.codingpit.muviss.notifications.EpisodeNotification
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals

class HeadlessCheckTest {

    private val steps = mutableListOf<String>()
    private val sent = mutableListOf<EpisodeNotification>()

    private fun check(enabled: Boolean, results: List<NewEpisodesResult>, ownKey: Boolean = false) = runBlocking {
        headlessCheck(
            notificationsEnabled = flowOf(enabled).unlessOwnKey { ownKey },
            awaitLocale = { steps += "locale" },
            refresh = {
                steps += "refresh"
                results
            },
            notify = { sent += it },
            describe = { found -> found.singleOrNull()?.let { EpisodeNotification(it.title, "out") } },
        )
    }

    @Test
    fun `with notifications off it asks for nothing`() {
        check(enabled = false, results = emptyList())

        assertEquals(emptyList(), steps)
        assertEquals(emptyList(), sent)
    }

    @Test
    fun `it sets the language before refreshing and posts what it found`() {
        check(enabled = true, results = listOf(NewEpisodesResult(MediaId.tmdbTv("1"), "Severance", 1, "S2E1")))

        assertEquals(listOf("locale", "refresh"), steps)
        assertEquals(listOf(EpisodeNotification("Severance", "out")), sent)
    }

    @Test
    fun `with an Own TMDB Key stored it refreshes nothing`() {
        check(enabled = true, results = listOf(NewEpisodesResult(MediaId.tmdbTv("1"), "Severance", 1, "S2E1")), ownKey = true)

        assertEquals(emptyList(), steps)
        assertEquals(emptyList(), sent)
    }

    @Test
    fun `nothing new posts nothing`() {
        check(enabled = true, results = emptyList())

        assertEquals(emptyList(), sent)
    }
}
