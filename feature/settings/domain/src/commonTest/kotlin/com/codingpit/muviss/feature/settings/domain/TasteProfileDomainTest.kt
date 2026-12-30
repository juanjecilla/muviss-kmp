package com.codingpit.muviss.feature.settings.domain

import com.codingpit.muviss.feature.settings.api.TasteChoices
import com.codingpit.muviss.feature.settings.api.TasteItem
import com.codingpit.muviss.feature.settings.api.TasteKind
import com.codingpit.muviss.models.GenreKey
import com.codingpit.muviss.models.MediaType
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

private class FakeTasteRepository : TasteProfileRepository {
    val writes = mutableListOf<Pair<TasteItem, Boolean>>()
    override fun observe(): Flow<List<TasteItem>> = flowOf(emptyList())
    override suspend fun setLiked(item: TasteItem, liked: Boolean) {
        writes += item to liked
    }
}

class TasteProfileDomainTest {

    private val action = TasteItem(TasteKind.GENRE, "movie:28", "Action")
    private val talk = TasteItem(TasteKind.GENRE, "tv:10767", "Talk")
    private val netflix = TasteItem(TasteKind.SERVICE, "8", "Netflix")

    @Test
    fun item_id_is_kind_colon_value_and_matches_the_stored_key() {
        assertEquals("GENRE:movie:28", action.id)
        assertEquals("SERVICE:8", netflix.id)
    }

    @Test
    fun bundled_onboarding_genres_are_twelve_tmdb_ids_per_type_and_round_trip_through_taste_rules() {
        // The same ids the Muted Genres page keys on (ADR 0031): a Taste like must be the row a Muted Genre would stand for.
        assertEquals(12, TasteChoices.movieGenres.size)
        assertEquals(12, TasteChoices.tvGenres.size)
        for ((type, items) in listOf(MediaType.MOVIE to TasteChoices.movieGenres, MediaType.TV to TasteChoices.tvGenres)) {
            for (item in items) {
                val id = item.value.substringAfter(':')
                assertEquals(item, TasteRules.genreItem(type, id, item.label), "${item.value} is built as Settings builds it")
                assertEquals(GenreKey(type, id), TasteRules.genreKeyOf(item), "${item.value} parses back to its key")
            }
        }
        val mutable = setOf("10763", "10764", "10766", "10767") // Talk, News, Reality, Soap: the Muted Genres page's TV choices
        assertTrue(TasteChoices.tvGenres.none { TasteRules.genreKeyOf(it)?.id in mutable }, "a page chip is never a genre that page can mute")
    }

    @Test
    fun a_genre_item_parses_to_the_muted_genre_key_it_stands_for() {
        assertEquals(GenreKey(MediaType.MOVIE, "28"), TasteRules.genreKeyOf(action))
        assertEquals(GenreKey(MediaType.TV, "10767"), TasteRules.genreKeyOf(talk))
    }

    @Test
    fun a_malformed_genre_value_has_no_key_and_is_never_refused() {
        val malformed = TasteItem(TasteKind.GENRE, "tv", "Talk")
        assertNull(TasteRules.genreKeyOf(malformed))
        assertTrue(TasteRules.canLike(malformed, setOf(GenreKey(MediaType.TV, "10767"))))
    }

    @Test
    fun a_muted_genre_cannot_be_liked() {
        assertFalse(TasteRules.canLike(talk, setOf(GenreKey(MediaType.TV, "10767"))))
    }

    @Test
    fun the_same_numeric_genre_of_the_other_type_is_not_refused() {
        // TMDB reuses numbers across movie and TV genres, so muting TV 10767 must not block movie 10767.
        assertTrue(TasteRules.canLike(TasteItem(TasteKind.GENRE, "movie:10767", "X"), setOf(GenreKey(MediaType.TV, "10767"))))
    }

    @Test
    fun non_genre_kinds_are_never_refused_by_muting() {
        assertTrue(TasteRules.canLike(netflix, setOf(GenreKey(MediaType.TV, "8"))))
    }

    @Test
    fun liking_a_muted_genre_is_refused_and_writes_nothing() = runTest {
        val repository = FakeTasteRepository()
        val useCase = SetTasteItemUseCase(repository, flowOf(setOf(GenreKey(MediaType.TV, "10767"))))

        val accepted = useCase(talk, liked = true)

        assertFalse(accepted)
        assertEquals(emptyList(), repository.writes)
    }

    @Test
    fun liking_a_genre_that_was_muted_a_moment_ago_is_accepted_once_unmuted() = runTest {
        val repository = FakeTasteRepository()
        val muted = MutableStateFlow(setOf(GenreKey(MediaType.TV, "10767")))
        val useCase = SetTasteItemUseCase(repository, muted)
        assertFalse(useCase(talk, liked = true))

        muted.value = emptySet()

        assertTrue(useCase(talk, liked = true))
        assertEquals(listOf(talk to true), repository.writes)
    }

    @Test
    fun unliking_is_never_refused_even_for_a_muted_genre() = runTest {
        val repository = FakeTasteRepository()
        val useCase = SetTasteItemUseCase(repository, flowOf(setOf(GenreKey(MediaType.TV, "10767"))))

        assertTrue(useCase(talk, liked = false))
        assertEquals(listOf(talk to false), repository.writes)
    }

    @Test
    fun the_muted_set_is_read_when_the_write_happens() = runTest {
        val muted = MutableStateFlow<Set<GenreKey>>(emptySet())
        val useCase = SetTasteItemUseCase(FakeTasteRepository(), muted)
        assertEquals(emptySet(), muted.first())
        assertTrue(useCase(action, liked = true))
    }

    @Test
    fun a_like_on_a_genre_muted_now_is_not_observed_and_returns_when_unmuted() = runTest {
        val stored = object : TasteProfileRepository {
            override fun observe(): Flow<List<TasteItem>> = flowOf(listOf(action, netflix))
            override suspend fun setLiked(item: TasteItem, liked: Boolean) = Unit
        }
        val muted = MutableStateFlow(setOf(GenreKey(MediaType.MOVIE, "28")))
        val observe = ObserveTasteProfileUseCase(stored, muted)

        assertEquals(listOf(netflix), observe().first(), "a like that came in by sync or restore while muted")

        muted.value = emptySet()

        assertEquals(listOf(action, netflix), observe().first(), "the row was kept, so unmuting brings it back")
    }
}

class ServiceRegionTest {

    /**
     * Drift guard (#1297): a service listed under different ids in two regions must be one same-service group. A new
     * region that lists a known service under a new id fails here until [TasteChoices.sameService] is updated.
     */
    @Test
    fun every_id_a_service_is_listed_under_is_in_one_same_service_group() {
        val byLabel = TasteChoices.serviceRegions.flatMap { TasteChoices.servicesFor(it) }.groupBy { it.label }
        for ((label, items) in byLabel) {
            val ids = items.map { it.value.toInt() }.toSet()
            for (id in ids) {
                assertTrue(ids.all { it in TasteChoices.sameService(id) }, "$label: $ids is not one service group")
            }
        }
    }

    @Test
    fun a_region_tag_gives_its_region_and_a_tag_without_one_gives_null() {
        assertEquals("ES", SupportedLocales.regionOf("es-ES"))
        assertEquals("BR", SupportedLocales.regionOf("pt_br"))
        assertEquals("TW", SupportedLocales.regionOf("zh-Hant-TW"))
        assertNull(SupportedLocales.regionOf("es"))
        assertNull(SupportedLocales.regionOf("en-419"))
        assertNull(SupportedLocales.regionOf(null))
    }

    @Test
    fun a_two_letter_subtag_after_an_extension_or_private_use_marker_is_not_a_region() {
        assertNull(SupportedLocales.regionOf("en-x-es"))
        assertNull(SupportedLocales.regionOf("x-es"))
        assertNull(SupportedLocales.regionOf("en-u-rg-eszzzz"))
        assertEquals("US", SupportedLocales.regionOf("en-US-x-es"))
    }
}
