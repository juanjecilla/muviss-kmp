@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.codingpit.muviss.feature.settings.ui

import com.codingpit.muviss.feature.settings.api.TasteItem
import com.codingpit.muviss.feature.settings.api.TasteKind
import com.codingpit.muviss.feature.settings.api.TasteProfileApi
import com.codingpit.muviss.feature.settings.domain.AppSettings
import com.codingpit.muviss.feature.settings.domain.GenreCatalog
import com.codingpit.muviss.feature.settings.domain.LoadGenresUseCase
import com.codingpit.muviss.feature.settings.domain.LoadServiceCatalogUseCase
import com.codingpit.muviss.feature.settings.domain.MutedGenreEntry
import com.codingpit.muviss.feature.settings.domain.ObserveSettingsUseCase
import com.codingpit.muviss.feature.settings.domain.TasteCatalog
import com.codingpit.muviss.feature.settings.domain.WatchProviderCatalog
import com.codingpit.muviss.models.Genre
import com.codingpit.muviss.models.GenreKey
import com.codingpit.muviss.models.MediaSummary
import com.codingpit.muviss.models.MediaType
import com.codingpit.muviss.models.MetadataError
import com.codingpit.muviss.models.WatchProvider
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private class FakeTasteApi : TasteProfileApi {
    val liked = MutableStateFlow<List<TasteItem>>(emptyList())
    val calls = mutableListOf<Pair<TasteItem, Boolean>>()
    override fun observe(): Flow<List<TasteItem>> = liked
    override suspend fun setLiked(item: TasteItem, liked: Boolean): Boolean {
        calls += item to liked
        return true
    }
}

private class FakeCatalog(var failure: Throwable? = null) : GenreCatalog {
    override suspend fun genres(type: MediaType): Result<List<Genre>> = failure?.let { Result.failure(it) }
        ?: Result.success(if (type == MediaType.TV) listOf(Genre("10767", "Talk"), Genre("18", "Drama")) else listOf(Genre("28", "Action")))

    override suspend fun examples(type: MediaType, genreId: String, limit: Int): Result<List<MediaSummary>> = Result.success(emptyList())
}

/** TMDB's service lists per region and media type; a region absent from [byRegion] fails, as an offline call does. */
private class FakeServices(val byRegion: Map<String, List<WatchProvider>>) : WatchProviderCatalog {
    var offline = false
    val asked = mutableListOf<String>()

    override suspend fun providers(type: MediaType, region: String): Result<List<WatchProvider>> {
        asked += region
        val listed = byRegion[region]
        return if (offline || listed == null) Result.failure(MetadataError.Offline()) else Result.success(listed)
    }
}

/** Each region's answer is held until the test completes it, so the order answers arrive in is the test's to pick. */
private class GatedServices : WatchProviderCatalog {
    private val gates = mutableMapOf<String, CompletableDeferred<List<WatchProvider>>>()

    private fun gate(region: String) = gates.getOrPut(region) { CompletableDeferred() }

    fun complete(region: String, listed: List<WatchProvider>) {
        gate(region).complete(listed)
    }

    override suspend fun providers(type: MediaType, region: String): Result<List<WatchProvider>> = Result.success(gate(region).await())
}

private fun service(id: String, name: String) = WatchProvider(id = id, name = name)

/**
 * The editor's view model over fakes: what is liked, what is muted and what TMDB offers
 * combine into the chips the screen draws.
 */
class TasteProfileViewModelTest {

    @BeforeTest
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @AfterTest
    fun tearDown() = Dispatchers.resetMain()

    private fun viewModel(
        api: TasteProfileApi,
        muted: Set<GenreKey>,
        catalog: GenreCatalog,
        services: WatchProviderCatalog = FakeServices(emptyMap()),
        region: String = "US",
    ): Pair<TasteProfileViewModel, FakeRepository> {
        val repository = FakeRepository(AppSettings(region = region, mutedGenres = muted.map { MutedGenreEntry(it, "") }))
        val vm = TasteProfileViewModel(api, ObserveSettingsUseCase(repository), LoadGenresUseCase(catalog), LoadServiceCatalogUseCase(services))
        return vm to repository
    }

    @Test
    fun a_liked_item_is_marked_liked_and_a_muted_genre_is_marked_muted() = runTest {
        val api = FakeTasteApi().apply { liked.value = listOf(TasteItem(TasteKind.GENRE, "movie:28", "Action")) }
        val (vm, _) = viewModel(api, setOf(GenreKey(MediaType.TV, "10767")), FakeCatalog())

        val state = vm.state.first { !it.loading }

        assertTrue(state.movieGenres.single().liked)
        assertTrue(state.tvGenres.single { it.item.value == "tv:10767" }.muted)
        assertFalse(state.tvGenres.single { it.item.value == "tv:18" }.muted)
    }

    @Test
    fun the_fixed_options_are_offered_whatever_the_network_says() = runTest {
        val (vm, _) = viewModel(FakeTasteApi(), emptySet(), FakeCatalog(MetadataError.Offline()))

        val state = vm.state.first { !it.loading }

        assertTrue(state.genresFailed)
        assertTrue(state.movieGenres.isEmpty())
        assertEquals(TasteCatalog.services.size, state.services.size)
        assertEquals(TasteCatalog.companies.size, state.companies.size)
    }

    @Test
    fun tapping_an_option_asks_the_api_for_the_opposite_of_its_state() = runTest {
        val api = FakeTasteApi()
        val (vm, _) = viewModel(api, emptySet(), FakeCatalog())
        val netflix = vm.state.first { !it.loading }.services.single { it.item.label == "Netflix" }

        vm.onToggle(netflix)

        assertEquals(listOf(netflix.item to true), api.calls)
    }

    @Test
    fun the_curated_services_come_first_and_TMDB_storefronts_only_behind_more_services() = runTest {
        // A recorded-shape US list: two curated services (Netflix 8, Hulu 15), a transactional storefront (Apple TV Store 2,
        // left out by TRANSACTIONAL_STOREFRONTS, #1287) and a channel (2100).
        val listed = listOf(service("8", "Netflix"), service("2", "Apple TV Store"), service("15", "Hulu"), service("2100", "Some Channel"))
        val (vm, _) = viewModel(FakeTasteApi(), emptySet(), FakeCatalog(), FakeServices(mapOf("US" to listed)), region = "US")

        val state = vm.state.first { it.moreServices.isNotEmpty() }

        assertEquals(TasteCatalog.servicesFor("US").map { it.id }, state.services.map { it.item.id })
        assertEquals(listOf("2100"), state.moreServices.map { it.item.value })
        assertFalse(state.moreServicesOpen)

        vm.onMoreServices()

        assertTrue(vm.state.value.moreServicesOpen)
    }

    @Test
    fun a_saved_storefront_stays_in_the_main_list_and_is_not_repeated_under_more_services() = runTest {
        val storefront = TasteItem(TasteKind.SERVICE, "2", "Apple TV Store")
        val api = FakeTasteApi().apply { liked.value = listOf(storefront) }
        val listed = listOf(service("8", "Netflix"), service("2", "Apple TV Store"), service("2100", "Some Channel"))
        val (vm, _) = viewModel(api, emptySet(), FakeCatalog(), FakeServices(mapOf("US" to listed)), region = "US")

        val state = vm.state.first { it.moreServices.isNotEmpty() }

        assertTrue(state.services.single { it.item.id == storefront.id }.liked)
        assertEquals(listOf("2100"), state.moreServices.map { it.item.value })
    }

    @Test
    fun a_saved_channel_is_listed_under_services_and_only_the_other_channels_under_more_services() = runTest {
        // Saved channel 2100 is not a curated service: it must read as liked once, and 2200 is the only one left for More services.
        val api = FakeTasteApi().apply { liked.value = listOf(TasteItem(TasteKind.SERVICE, "2100", "Some Channel")) }
        val listed = listOf(service("2100", "Some Channel"), service("2200", "Other Channel"))
        val (vm, _) = viewModel(api, emptySet(), FakeCatalog(), FakeServices(mapOf("US" to listed)), region = "US")

        val state = vm.state.first { it.moreServices.isNotEmpty() }

        assertTrue(state.services.single { it.item.value == "2100" }.liked)
        assertEquals(listOf("2200"), state.moreServices.map { it.item.value })
    }

    @Test
    fun a_genre_muted_after_load_is_disabled_without_a_reload() = runTest {
        val (vm, repository) = viewModel(FakeTasteApi(), emptySet(), FakeCatalog())
        assertFalse(vm.state.first { !it.loading }.tvGenres.single { it.item.value == "tv:10767" }.muted)

        repository.settings.value = repository.settings.value.copy(mutedGenres = listOf(MutedGenreEntry(GenreKey(MediaType.TV, "10767"), "Talk")))

        assertTrue(vm.state.first { s -> s.tvGenres.any { it.muted } }.tvGenres.single { it.item.value == "tv:10767" }.muted)
    }

    @Test
    fun a_retry_after_a_failed_load_brings_the_genres_in() = runTest {
        val catalog = FakeCatalog(MetadataError.Offline())
        val (vm, _) = viewModel(FakeTasteApi(), emptySet(), catalog)
        assertTrue(vm.state.first { !it.loading }.genresFailed)

        catalog.failure = null
        vm.retryGenres()

        val state = vm.state.value
        assertFalse(state.genresFailed)
        assertEquals(listOf("movie:28"), state.movieGenres.map { it.item.value })
    }

    @Test
    fun a_liked_genre_stays_on_offer_offline_so_it_can_be_unliked() = runTest {
        val action = TasteItem(TasteKind.GENRE, "movie:28", "Action")
        val api = FakeTasteApi().apply { liked.value = listOf(action) }
        val (vm, _) = viewModel(api, emptySet(), FakeCatalog(MetadataError.Offline()))

        val state = vm.state.first { !it.loading }

        assertTrue(state.genresFailed)
        assertEquals(listOf(action to true), state.movieGenres.map { it.item to it.liked })
        assertTrue(state.tvGenres.isEmpty())
    }

    @Test
    fun a_liked_genre_tmdb_also_returns_is_offered_once() = runTest {
        val api = FakeTasteApi().apply { liked.value = listOf(TasteItem(TasteKind.GENRE, "movie:28", "Action")) }
        val (vm, _) = viewModel(api, emptySet(), FakeCatalog())

        assertEquals(listOf("movie:28"), vm.state.first { !it.loading }.movieGenres.map { it.item.value })
    }

    @Test
    fun the_curated_list_for_the_region_comes_first_and_TMDB_s_other_services_wait_behind_more() = runTest {
        val services = FakeServices(mapOf("ES" to listOf(service("119", "Amazon Prime Video"), service("8", "Netflix"), service("2241", "Movistar Plus+"))))
        val (vm, _) = viewModel(FakeTasteApi(), emptySet(), FakeCatalog(), services, region = "ES")

        val state = vm.state.first { it.moreServices.isNotEmpty() }

        assertEquals(TasteCatalog.servicesFor("ES").map { it.id }, state.services.map { it.item.id })
        assertFalse(state.services.any { it.item.value == "15" }, "Hulu is not offered in Spain, so it is not listed")
        assertEquals("Amazon Prime Video", state.services.single { it.item.value == "119" }.item.label)
        assertEquals(listOf("2241"), state.moreServices.map { it.item.value }, "only what the curated list does not already show")
    }

    @Test
    fun a_saved_service_the_region_does_not_list_is_still_offered_so_it_can_be_unliked() = runTest {
        val hulu = TasteItem(TasteKind.SERVICE, "15", "Hulu")
        val api = FakeTasteApi().apply { liked.value = listOf(hulu) }
        val services = FakeServices(mapOf("ES" to listOf(service("8", "Netflix"))))
        val (vm, _) = viewModel(api, emptySet(), FakeCatalog(), services, region = "ES")

        val state = vm.state.first { !it.loading }

        val saved = state.services.single { it.item.value == "15" }
        assertTrue(saved.liked)
        assertEquals(TasteCatalog.servicesFor("ES").map { it.value } + "15", state.services.map { it.item.value })
    }

    @Test
    fun offline_the_fixed_services_are_offered_and_a_saved_one_is_not_lost() = runTest {
        val netflix = TasteItem(TasteKind.SERVICE, "8", "Netflix")
        val api = FakeTasteApi().apply { liked.value = listOf(netflix) }
        val (vm, _) = viewModel(api, emptySet(), FakeCatalog(), FakeServices(emptyMap()))

        val state = vm.state.first { !it.loading }

        assertEquals(TasteCatalog.services.map { it.id }, state.services.map { it.item.id })
        assertTrue(state.services.single { it.item.id == netflix.id }.liked)
    }

    @Test
    fun offline_in_spain_the_fallback_is_the_spanish_list_and_a_saved_service_from_another_region_is_its_spanish_chip() = runTest {
        val paramount = TasteItem(TasteKind.SERVICE, "531", "Paramount+")
        val amazon = TasteItem(TasteKind.SERVICE, "9", "Amazon Prime Video")
        val api = FakeTasteApi().apply { liked.value = listOf(paramount, amazon) }
        val (vm, _) = viewModel(api, emptySet(), FakeCatalog(), FakeServices(emptyMap()), region = "ES")

        val state = vm.state.first { !it.loading }

        val spanish = TasteCatalog.servicesFor("ES").map { it.id }
        assertEquals(spanish + listOf(paramount.id), state.services.map { it.item.id }, "Amazon 9 is the Spanish 119 chip, not a second one")
        assertTrue(state.services.single { it.item.id == paramount.id }.liked)
        assertTrue(state.services.single { it.item.id == "SERVICE:119" }.liked)
    }

    @Test
    fun a_service_saved_under_the_us_id_is_liked_on_the_spanish_chip_when_spain_lists_it() = runTest {
        val amazonInUs = TasteItem(TasteKind.SERVICE, "9", "Amazon Prime Video")
        val api = FakeTasteApi().apply { liked.value = listOf(amazonInUs) }
        val services = FakeServices(mapOf("ES" to listOf(service("119", "Amazon Prime Video"), service("8", "Netflix"))))
        val (vm, _) = viewModel(api, emptySet(), FakeCatalog(), services, region = "ES")

        val state = vm.state.first { !it.loading }

        assertEquals(TasteCatalog.servicesFor("ES").map { it.value }, state.services.map { it.item.value }, "Amazon 9 is the Spanish 119 chip, not a second one")
        assertTrue(state.services.single { it.item.value == "119" }.liked)
    }

    @Test
    fun unliking_a_service_chip_clears_the_saved_row_from_another_region() = runTest {
        val amazon = TasteItem(TasteKind.SERVICE, "9", "Amazon Prime Video")
        val api = FakeTasteApi().apply { liked.value = listOf(amazon) }
        val (vm, _) = viewModel(api, emptySet(), FakeCatalog(), FakeServices(mapOf("ES" to listOf(service("119", "Amazon Prime Video")))), region = "ES")
        val chip = vm.state.first { !it.loading }.services.single { it.item.id == "SERVICE:119" }

        vm.onToggle(chip)

        assertEquals(listOf(amazon to false), api.calls, "the saved row is unliked, not a row for the chip's own id")
    }

    @Test
    fun changing_region_reloads_the_services_for_the_new_region() = runTest {
        val services = FakeServices(mapOf("US" to listOf(service("15", "Hulu")), "ES" to listOf(service("2241", "Movistar Plus+"))))
        val (vm, repository) = viewModel(FakeTasteApi(), emptySet(), FakeCatalog(), services, region = "US")
        assertEquals(TasteCatalog.servicesFor("US").map { it.id }, vm.state.first { !it.loading }.services.map { it.item.id })

        repository.settings.value = repository.settings.value.copy(region = "ES")

        assertEquals(TasteCatalog.servicesFor("ES").map { it.id }, vm.state.value.services.map { it.item.id })
        assertEquals(listOf("2241"), vm.state.value.moreServices.map { it.item.value })
        assertEquals(listOf("US", "US", "ES", "ES"), services.asked)
    }

    @Test
    fun the_curated_list_is_offered_at_once_and_a_superseded_more_answer_never_publishes() = runTest {
        val services = GatedServices()
        val (vm, repository) = viewModel(FakeTasteApi(), emptySet(), FakeCatalog(), services, region = "US")
        vm.state.first { !it.loading }

        assertEquals(TasteCatalog.servicesFor("US").map { it.id }, vm.state.value.services.map { it.item.id }, "the curated list needs no network")
        assertTrue(vm.state.value.moreServices.isEmpty(), "More services waits while the US catalogue is still loading")

        repository.settings.value = repository.settings.value.copy(region = "ES")
        services.complete("ES", listOf(service("2241", "Movistar Plus+")))
        assertEquals(listOf("2241"), vm.state.value.moreServices.map { it.item.value })

        services.complete("US", listOf(service("15", "Hulu")))
        assertEquals(listOf("2241"), vm.state.value.moreServices.map { it.item.value }, "the US answer arrived after the change to Spain and is dropped")
    }

    @Test
    fun more_services_stays_empty_when_the_catalogue_fails_and_the_curated_list_is_kept() = runTest {
        val services = GatedServices()
        val (vm, _) = viewModel(FakeTasteApi(), emptySet(), FakeCatalog(), services, region = "US")
        vm.state.first { !it.loading }
        assertEquals(TasteCatalog.servicesFor("US").map { it.id }, vm.state.value.services.map { it.item.id })
        assertTrue(vm.state.value.moreServices.isEmpty())

        services.complete("US", emptyList())

        assertEquals(TasteCatalog.servicesFor("US").map { it.id }, vm.state.value.services.map { it.item.id })
        assertTrue(vm.state.value.moreServices.isEmpty(), "a failed catalogue leaves nothing to open")
    }
}
