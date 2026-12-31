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
    fun the_whole_catalogue_is_kept_minus_the_storefronts_and_nothing_is_cut_per_media_type() = runTest {
        // #1286: "More services" shows TMDB's full list, storefronts and channels included, minus the transactional
        // storefronts of TRANSACTIONAL_STOREFRONTS (#1287, owner ruling). Ids 2, 3 and 10 are dropped; nothing else is cut.
        val movies = (1..45).map { provider(it, "Movie service $it") }
        val series = (46..50).map { provider(it, "Series service $it") }
        val catalog = FakeWatchProviderCatalog(mapOf("US:movie" to movies, "US:tv" to series))

        val items = LoadServiceCatalogUseCase(catalog)("US").getOrThrow()

        assertEquals((1..50).filterNot { it in setOf(2, 3, 10) }.map { it.toString() }, items.map { it.value })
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
            provider(2303, "Paramount Plus Premium"),
        ),
        "US:tv" to listOf(
            provider(8, "Netflix"),
            provider(350, "Apple TV"),
            provider(175, "Netflix Kids"),
            provider(9, "Amazon Prime Video"),
            provider(15, "Hulu"),
            provider(1899, "HBO Max"),
            provider(337, "Disney Plus"),
            provider(2303, "Paramount Plus Premium"),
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
        "GB:movie" to listOf(
            provider(8, "Netflix"),
            provider(9, "Amazon Prime Video"),
            provider(350, "Apple TV"),
            provider(337, "Disney Plus"),
            provider(1899, "HBO Max"),
            provider(531, "Paramount Plus"),
            provider(2303, "Paramount Plus Premium"),
        ),
        "GB:tv" to listOf(
            provider(8, "Netflix"),
            provider(9, "Amazon Prime Video"),
            provider(350, "Apple TV"),
            provider(337, "Disney Plus"),
            provider(1899, "HBO Max"),
            provider(531, "Paramount Plus"),
            provider(2303, "Paramount Plus Premium"),
        ),
        "FR:movie" to listOf(
            provider(8, "Netflix"),
            provider(119, "Amazon Prime Video"),
            provider(350, "Apple TV"),
            provider(337, "Disney Plus"),
            provider(531, "Paramount Plus"),
            provider(1899, "HBO Max"),
            provider(2303, "Paramount Plus Premium"),
        ),
        "FR:tv" to listOf(
            provider(8, "Netflix"),
            provider(119, "Amazon Prime Video"),
            provider(350, "Apple TV"),
            provider(337, "Disney Plus"),
            provider(531, "Paramount Plus"),
            provider(1899, "HBO Max"),
            provider(2303, "Paramount Plus Premium"),
        ),
        "DE:movie" to listOf(
            provider(8, "Netflix"),
            provider(9, "Amazon Prime Video"),
            provider(350, "Apple TV"),
            provider(337, "Disney Plus"),
            provider(531, "Paramount Plus"),
            provider(1899, "HBO Max"),
        ),
        "DE:tv" to listOf(
            provider(8, "Netflix"),
            provider(9, "Amazon Prime Video"),
            provider(350, "Apple TV"),
            provider(337, "Disney Plus"),
            provider(531, "Paramount Plus"),
            provider(1899, "HBO Max"),
        ),
        "IT:movie" to listOf(
            provider(8, "Netflix"),
            provider(119, "Amazon Prime Video"),
            provider(350, "Apple TV"),
            provider(337, "Disney Plus"),
            provider(531, "Paramount Plus"),
            provider(1899, "HBO Max"),
        ),
        "IT:tv" to listOf(
            provider(8, "Netflix"),
            provider(119, "Amazon Prime Video"),
            provider(350, "Apple TV"),
            provider(337, "Disney Plus"),
            provider(531, "Paramount Plus"),
            provider(1899, "HBO Max"),
        ),
        "BR:movie" to listOf(
            provider(8, "Netflix"),
            provider(119, "Amazon Prime Video"),
            provider(350, "Apple TV"),
            provider(337, "Disney Plus"),
            provider(531, "Paramount Plus"),
            provider(1899, "HBO Max"),
            provider(2303, "Paramount Plus Premium"),
        ),
        "BR:tv" to listOf(
            provider(8, "Netflix"),
            provider(119, "Amazon Prime Video"),
            provider(350, "Apple TV"),
            provider(337, "Disney Plus"),
            provider(531, "Paramount Plus"),
            provider(1899, "HBO Max"),
            provider(2303, "Paramount Plus Premium"),
        ),
        "JP:movie" to listOf(
            provider(8, "Netflix"),
            provider(9, "Amazon Prime Video"),
            provider(350, "Apple TV"),
            provider(337, "Disney Plus"),
            provider(15, "Hulu"),
        ),
        "JP:tv" to listOf(
            provider(8, "Netflix"),
            provider(9, "Amazon Prime Video"),
            provider(350, "Apple TV"),
            provider(337, "Disney Plus"),
            provider(15, "Hulu"),
        ),
    )

    private fun listedIn(region: String, id: String): Boolean = listOf("movie", "tv").any { type ->
        recorded.getValue("$region:$type").any { it.id == id }
    }

    @Test
    fun every_supported_region_has_its_own_fallback_list() {
        assertEquals(SupportedLocales.regions.map { it.code }.toSet(), TasteChoices.serviceRegions)
    }

    @Test
    fun every_fallback_id_is_listed_by_tmdb_in_its_own_region() {
        for (region in SupportedLocales.regions.map { it.code }) {
            for (item in TasteChoices.servicesFor(region)) {
                assertTrue(listedIn(region, item.value), "${item.label} (${item.value}) is listed in $region")
            }
        }
    }

    @Test
    fun each_region_offers_exactly_the_expected_service_ids() {
        val expected = mapOf(
            "US" to listOf("8", "9", "337", "1899", "350", "15", "2303"),
            "GB" to listOf("8", "9", "337", "1899", "350", "531"),
            "DE" to listOf("8", "9", "337", "1899", "350", "531"),
            "FR" to listOf("8", "119", "337", "1899", "350", "531"),
            "IT" to listOf("8", "119", "337", "1899", "350", "531"),
            "BR" to listOf("8", "119", "337", "1899", "350", "531"),
            "ES" to listOf("8", "119", "337", "1899", "350"),
            "JP" to listOf("8", "9", "337", "350", "15"),
        )
        for ((region, ids) in expected) {
            assertEquals(ids, TasteChoices.servicesFor(region).map { it.value }, "service ids for $region")
        }
    }

    @Test
    fun amazon_prime_video_is_9_where_tmdb_lists_it_as_9_and_119_elsewhere() {
        assertEquals("9", TasteChoices.servicesFor("US").single { it.label == "Amazon Prime Video" }.value)
        assertEquals("119", TasteChoices.servicesFor("ES").single { it.label == "Amazon Prime Video" }.value)
        assertFalse(listedIn("ES", "9"))
        assertFalse(listedIn("US", "119"))
    }

    @Test
    fun paramount_plus_is_531_in_europe_and_brazil_and_premium_in_the_us_and_absent_in_spain_and_japan() {
        assertEquals("531", TasteChoices.servicesFor("GB").single { it.label == "Paramount+" }.value)
        assertEquals("2303", TasteChoices.servicesFor("US").single { it.label == "Paramount+" }.value)
        assertFalse(TasteChoices.servicesFor("ES").any { it.label == "Paramount+" })
        assertFalse(TasteChoices.servicesFor("JP").any { it.label == "Paramount+" })
        assertFalse(listedIn("US", "531"))
        assertFalse(listedIn("ES", "531"))
        assertFalse(listedIn("JP", "531"))
    }

    @Test
    fun max_is_absent_in_japan_where_tmdb_lists_its_u_next_channel_instead() {
        assertFalse(TasteChoices.servicesFor("JP").any { it.value == "1899" })
        assertFalse(listedIn("JP", "1899"))
    }

    @Test
    fun an_unknown_region_gets_the_us_fallback() {
        assertEquals(TasteChoices.servicesFor("US"), TasteChoices.servicesFor("XX"))
        assertEquals(TasteChoices.servicesFor("US"), TasteChoices.services)
    }

    @Test
    fun the_curated_hulu_id_is_a_us_service_and_spain_lists_no_hulu() {
        assertTrue(listedIn("US", TasteChoices.services.single { it.label == "Hulu" }.value))
        assertFalse(listedIn("ES", "15"))
    }

    @Test
    fun the_us_and_spanish_amazon_ids_are_each_listed_only_in_their_region() {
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
    fun a_transactional_storefront_is_not_offered() = runTest {
        // "Apple TV Store" (2) and "Google Play Movies" (3) rent and sell only; the streaming services stay.
        val catalog = FakeWatchProviderCatalog(
            mapOf("US:movie" to listOf(provider(2, "Apple TV Store"), provider(8, "Netflix"), provider(9, "Amazon Prime Video"), provider(3, "Google Play Movies"))),
        )

        val items = LoadServiceCatalogUseCase(catalog)("US").getOrThrow()

        assertEquals(listOf("8", "9"), items.map { it.value })
    }

    @Test
    fun the_storefront_list_names_the_three_verified_ids_and_no_streaming_service() {
        assertEquals(setOf("2", "3", "10"), LoadServiceCatalogUseCase.TRANSACTIONAL_STOREFRONTS)
    }
}
