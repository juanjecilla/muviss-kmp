package com.codingpit.muviss.feature.settings.domain

import com.codingpit.muviss.feature.settings.api.TasteChoices
import com.codingpit.muviss.feature.settings.api.TasteKind
import com.codingpit.muviss.models.MediaType
import com.codingpit.muviss.models.MetadataError
import com.codingpit.muviss.models.WatchProvider
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Answers per `"<REGION>:<type>"`; an absent key fails the way an offline call does. */
private class FakeWatchProviderCatalog(private val lists: Map<String, List<WatchProvider>>) : WatchProviderCatalog {
    var offline = false
    override suspend fun providers(type: MediaType, region: String): Result<List<WatchProvider>> {
        val key = "$region:${type.wireName}"
        return if (offline || key !in lists) Result.failure(MetadataError.Offline()) else Result.success(lists.getValue(key))
    }
}

private fun provider(id: Int, name: String) = WatchProvider(id = id.toString(), name = name)

class WatchProviderCatalogTest {

    @Test
    fun the_movie_and_series_lists_are_merged_by_id_keeping_tmdb_order() = runTest {
        val catalog = FakeWatchProviderCatalog(
            mapOf(
                "ES:movie" to listOf(provider(8, "Netflix"), provider(119, "Amazon Prime Video")),
                "ES:tv" to listOf(provider(8, "Netflix"), provider(337, "Disney Plus")),
            ),
        )

        val items = LoadServiceCatalogUseCase(catalog)("ES").getOrThrow()

        assertEquals(listOf("8", "119", "337"), items.map { it.value })
        assertTrue(items.all { it.kind == TasteKind.SERVICE })
        assertEquals("Disney Plus", items.last().label)
    }

    @Test
    fun each_media_type_is_cut_to_the_limit_before_merging() = runTest {
        val movies = (11..15).map { provider(it, "Movie service $it") }
        val series = (16..20).map { provider(it, "Series service $it") }
        val catalog = FakeWatchProviderCatalog(mapOf("US:movie" to movies, "US:tv" to series))

        val items = LoadServiceCatalogUseCase(catalog, perType = 2)("US").getOrThrow()

        assertEquals(listOf("11", "12", "16", "17"), items.map { it.value })
    }

    @Test
    fun a_failed_media_type_is_skipped_while_the_other_still_answers() = runTest {
        val catalog = FakeWatchProviderCatalog(mapOf("US:tv" to listOf(provider(15, "Hulu"))))

        val items = LoadServiceCatalogUseCase(catalog)("US").getOrThrow()

        assertEquals(listOf("15"), items.map { it.value })
    }

    @Test
    fun offline_is_a_failure_so_the_caller_keeps_its_fixed_list() = runTest {
        val catalog = FakeWatchProviderCatalog(emptyMap()).apply { offline = true }

        assertTrue(LoadServiceCatalogUseCase(catalog)("US").isFailure)
    }

    @Test
    fun a_region_tmdb_lists_nothing_for_is_a_failure_not_an_empty_editor() = runTest {
        val catalog = FakeWatchProviderCatalog(mapOf("XX:movie" to emptyList(), "XX:tv" to emptyList()))

        assertTrue(LoadServiceCatalogUseCase(catalog)("XX").isFailure)
    }

    // Recorded 2026-12-04 from a read-only GET of TMDB's /watch/providers/{movie,tv}?watch_region={US,ES}, trimmed to the
    // first dozen entries of each list plus every curated id. The names are TMDB's own, so a rename shows up here.
    private val recorded = mapOf(
        "US:movie" to listOf(
            provider(8, "Netflix"),
            provider(350, "Apple TV"),
            provider(2, "Apple TV Store"),
            provider(175, "Netflix Kids"),
            provider(9, "Amazon Prime Video"),
            provider(15, "Hulu"),
            provider(1899, "HBO Max"),
            provider(337, "Disney Plus"),
        ),
        "US:tv" to listOf(
            provider(8, "Netflix"),
            provider(350, "Apple TV"),
            provider(175, "Netflix Kids"),
            provider(9, "Amazon Prime Video"),
            provider(15, "Hulu"),
            provider(1899, "HBO Max"),
            provider(337, "Disney Plus"),
        ),
        "ES:movie" to listOf(
            provider(8, "Netflix"),
            provider(119, "Amazon Prime Video"),
            provider(350, "Apple TV"),
            provider(2, "Apple TV Store"),
            provider(2241, "Movistar Plus+"),
            provider(1899, "HBO Max"),
            provider(337, "Disney Plus"),
        ),
        "ES:tv" to listOf(
            provider(8, "Netflix"),
            provider(119, "Amazon Prime Video"),
            provider(350, "Apple TV"),
            provider(2241, "Movistar Plus+"),
            provider(1899, "HBO Max"),
            provider(337, "Disney Plus"),
        ),
    )

    private fun listedIn(region: String, id: String): Boolean = listOf("movie", "tv").any { type ->
        recorded.getValue("$region:$type").any { it.id == id }
    }

    @Test
    fun the_curated_netflix_disney_max_and_apple_ids_are_listed_by_tmdb_in_both_regions() {
        val curated = TasteChoices.services.associateBy { it.label }
        listOf("Netflix", "Disney+", "Max", "Apple TV+").forEach { label ->
            val id = curated.getValue(label).value
            assertTrue(listedIn("US", id), "$label ($id) is listed in US")
            assertTrue(listedIn("ES", id), "$label ($id) is listed in ES")
        }
    }

    @Test
    fun the_curated_hulu_id_is_a_us_service_and_spain_lists_no_hulu() {
        assertTrue(listedIn("US", TasteChoices.services.single { it.label == "Hulu" }.value))
        assertFalse(listedIn("ES", "15"))
    }

    @Test
    fun the_curated_amazon_id_is_the_us_storefront_and_spain_lists_another() {
        // The fixed list is only the offline fallback; the live list names the right id per region.
        assertTrue(listedIn("US", "9"))
        assertFalse(listedIn("ES", "9"))
        assertTrue(listedIn("ES", "119"))
    }

    @Test
    fun the_editor_for_spain_is_built_from_the_recorded_spanish_lists() = runTest {
        val catalog = FakeWatchProviderCatalog(recorded.filterKeys { it.startsWith("ES:") })

        val items = LoadServiceCatalogUseCase(catalog)("ES").getOrThrow()

        // Apple TV Store (2) is in the recorded list and is left out: it only rents and sells (see TRANSACTIONAL_STOREFRONTS).
        assertEquals(listOf("8", "119", "350", "2241", "1899", "337"), items.map { it.value })
    }

    @Test
    fun a_transactional_storefront_is_not_offered_and_does_not_use_up_the_cut() = runTest {
        // "Apple TV Store" (2) rents and sells only; with a cut of two it must not take a place from a streaming service.
        val catalog = FakeWatchProviderCatalog(
            mapOf("US:movie" to listOf(provider(2, "Apple TV Store"), provider(8, "Netflix"), provider(9, "Amazon Prime Video"), provider(3, "Google Play Movies"))),
        )

        val items = LoadServiceCatalogUseCase(catalog, perType = 2)("US").getOrThrow()

        assertEquals(listOf("8", "9"), items.map { it.value })
    }

    @Test
    fun the_storefront_list_names_the_three_verified_ids_and_no_streaming_service() {
        assertEquals(setOf("2", "3", "10"), LoadServiceCatalogUseCase.TRANSACTIONAL_STOREFRONTS)
    }
}
