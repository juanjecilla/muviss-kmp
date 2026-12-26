@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.codingpit.muviss.feature.settings.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import com.codingpit.muviss.core.designsystem.theme.MuvissTheme
import com.codingpit.muviss.core.testing.GoldenSurface
import com.codingpit.muviss.core.testing.assertMatchesGolden
import com.codingpit.muviss.feature.settings.domain.GenreCatalog
import com.codingpit.muviss.feature.settings.domain.LoadGenresUseCase
import com.codingpit.muviss.feature.settings.domain.ObserveSettingsUseCase
import com.codingpit.muviss.models.Genre
import com.codingpit.muviss.models.GenreKey
import com.codingpit.muviss.models.MediaSummary
import com.codingpit.muviss.models.MediaType
import com.codingpit.muviss.models.MetadataError
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import java.util.Locale
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private class FakeGenres(
    private val tv: List<Genre> = listOf(Genre("10767", "Talk"), Genre("10763", "News"), Genre("18", "Drama")),
    private val movies: List<Genre> = listOf(Genre("99", "Documentary"), Genre("28", "Action")),
    var failure: Throwable? = null,
) : GenreCatalog {
    override suspend fun genres(type: MediaType): Result<List<Genre>> = failure?.let { Result.failure(it) } ?: Result.success(if (type == MediaType.TV) tv else movies)

    override suspend fun examples(type: MediaType, genreId: String, limit: Int) = Result.success(emptyList<MediaSummary>())
}

/** Settings > Muted genres (ADR 0031): the real view model over the same fakes as [CrashReportsSettingTest]. */
class MutedGenresScreenTest {
    private val original = Locale.getDefault()

    @BeforeTest
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @AfterTest
    fun tearDown() {
        Dispatchers.resetMain()
        Locale.setDefault(original)
    }

    @Test
    fun the_bar_names_the_screen_as_a_heading_and_its_back_leaves_it() = runComposeUiTest {
        var backs = 0
        setContent { MuvissTheme(darkTheme = false) { MutedGenresScreen(viewModel(), onBack = { backs++ }) } }

        onNode(hasText("Muted genres") and SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading)).assertExists()
        onNodeWithContentDescription("Back").performClick()
        assertEquals(1, backs)
    }

    private fun viewModel(repository: FakeRepository = FakeRepository(), genres: FakeGenres = FakeGenres()): MutedGenresViewModel {
        val actions = settingsActions(repository)
        return MutedGenresViewModel(ObserveSettingsUseCase(repository), actions, LoadGenresUseCase(genres))
    }

    @Test
    fun it_lists_the_default_muted_genres_ticked_and_the_catalogue_below() = runComposeUiTest {
        val vm = viewModel()
        setContent { MuvissTheme(darkTheme = false) { MutedGenresScreen(vm, onBack = {}) } }

        val talk = GenreOption(GenreKey(MediaType.TV, "10767"), "Talk", true)
        onNodeWithTag(mutedGenreTag(talk)).assertIsOn()
        onNodeWithTag(availableGenreTag(talk)).assertIsOn()
        onNodeWithTag(availableGenreTag(GenreOption(GenreKey(MediaType.TV, "18"), "Drama", false))).assertIsOff()
        assertEquals(setOf("10767", "10763", "10764"), vm.state.value.muted.map { it.key.id }.toSet())
        assertTrue(vm.state.value.available.first { it.key.id == "10767" }.muted)
        assertFalse(vm.state.value.available.first { it.key.id == "18" }.muted)
    }

    @Test
    fun tapping_a_genre_row_mutes_and_unmutes_it() = runTest {
        val vm = viewModel()
        val drama = vm.state.value.available.first { it.key.id == "18" }

        vm.onToggle(drama)
        assertTrue(vm.state.value.available.first { it.key.id == "18" }.muted)
        assertTrue(vm.state.value.muted.any { it.key.id == "18" })

        vm.onToggle(vm.state.value.available.first { it.key.id == "18" })
        assertFalse(vm.state.value.muted.any { it.key.id == "18" })
    }

    @Test
    fun switching_to_movies_lists_movie_genres_and_keeps_tv_ids_separate() = runTest {
        val vm = viewModel()

        vm.browse(MediaType.MOVIE)

        assertEquals(setOf("99", "28"), vm.state.value.available.map { it.key.id }.toSet())
        assertTrue(vm.state.value.available.all { it.key.type == MediaType.MOVIE && !it.muted })
    }

    @Test
    fun muting_a_movie_genre_does_not_mute_the_tv_genre_with_the_same_id() = runTest {
        val vm = viewModel(genres = FakeGenres(tv = listOf(Genre("99", "Some TV genre")), movies = listOf(Genre("99", "Documentary"))))
        vm.browse(MediaType.MOVIE)

        vm.onToggle(vm.state.value.available.single())
        vm.browse(MediaType.TV)

        assertFalse(vm.state.value.available.single().muted)
    }

    @Test
    fun offline_the_muted_list_still_renders_and_the_catalogue_offers_a_retry() = runTest {
        val genres = FakeGenres(failure = MetadataError.Offline())
        val vm = viewModel(genres = genres)

        assertTrue(vm.state.value.availableFailed)
        assertEquals(setOf("10767", "10763", "10764"), vm.state.value.muted.map { it.key.id }.toSet())

        genres.failure = null
        vm.retry()
        assertFalse(vm.state.value.availableFailed)
        assertTrue(vm.state.value.available.isNotEmpty())
    }

    @Test
    fun a_muted_genre_is_listed_under_the_catalogues_current_language_name() = runTest {
        // The default is stored as "Talk"; the catalogue speaks Spanish today (#387).
        val vm = viewModel(genres = FakeGenres(tv = listOf(Genre("10767", "Entrevistas"), Genre("10763", "Noticias"), Genre("10764", "Telerrealidad"))))

        assertEquals(setOf("Entrevistas", "Noticias", "Telerrealidad"), vm.state.value.muted.map { it.name }.toSet())
    }

    @Test
    fun offline_a_muted_genre_falls_back_to_the_name_it_was_stored_with() = runTest {
        val vm = viewModel(genres = FakeGenres(failure = MetadataError.Offline()))

        assertEquals(setOf("Talk", "News", "Reality"), vm.state.value.muted.map { it.name }.toSet())
    }

    @Test
    fun a_type_not_browsed_yet_keeps_its_stored_name_until_its_catalogue_loads() = runTest {
        val repository = FakeRepository()
        val vm = viewModel(repository, FakeGenres(movies = listOf(Genre("99", "Documental"))))
        repository.settings.value = repository.settings.value.copy(
            mutedGenres = repository.settings.value.mutedGenres + com.codingpit.muviss.feature.settings.domain.MutedGenreEntry(GenreKey(MediaType.MOVIE, "99"), "Documentary"),
        )
        assertEquals("Documentary", vm.state.value.muted.first { it.key.type == MediaType.MOVIE }.name)

        vm.browse(MediaType.MOVIE)

        assertEquals("Documental", vm.state.value.muted.first { it.key.type == MediaType.MOVIE }.name)
    }

    @Test
    fun a_slow_tv_catalogue_cannot_land_under_the_movies_tab() = runTest {
        val tvGate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val genres = object : GenreCatalog {
            override suspend fun genres(type: MediaType): Result<List<Genre>> = when (type) {
                MediaType.TV -> {
                    tvGate.await()
                    Result.success(listOf(Genre("10767", "Talk")))
                }

                MediaType.MOVIE -> Result.success(listOf(Genre("99", "Documentary")))
            }

            override suspend fun examples(type: MediaType, genreId: String, limit: Int) = Result.success(emptyList<MediaSummary>())
        }
        val vm = MutedGenresViewModel(ObserveSettingsUseCase(FakeRepository()), settingsActions(FakeRepository()), LoadGenresUseCase(genres))

        vm.browse(MediaType.MOVIE)
        tvGate.complete(Unit) // the first (TV) request finishes last

        assertEquals(MediaType.MOVIE, vm.state.value.browsing)
        assertEquals(listOf(GenreKey(MediaType.MOVIE, "99")), vm.state.value.available.map { it.key })
        assertFalse(vm.state.value.loadingAvailable)
    }

    @Test
    fun the_search_switch_is_stored() = runComposeUiTest {
        val repository = FakeRepository()
        val vm = viewModel(repository)
        setContent { MuvissTheme(darkTheme = false) { MutedGenresScreen(vm, onBack = {}) } }

        onNodeWithText("Also hide in search").performClick()

        assertTrue(repository.settings.value.mutedGenresInSearch)
    }

    @Test
    fun the_screen_says_so_when_nothing_is_muted() = runComposeUiTest {
        val repository = FakeRepository(com.codingpit.muviss.feature.settings.domain.AppSettings(mutedGenres = emptyList()))
        setContent { MuvissTheme(darkTheme = false) { MutedGenresScreen(viewModel(repository), onBack = {}) } }

        onNodeWithText("Nothing is muted").assertExists()
    }

    // #1965: TMDB orders by its own names, which the app replaces in Spanish.
    @Test
    fun both_lists_are_ordered_by_the_name_they_show() = runComposeUiTest {
        Locale.setDefault(Locale.forLanguageTag("es-ES"))
        val tv = listOf(Genre("18", "Drama"), Genre("10762", "Kids"), Genre("10768", "War & Politics"))
        val vm = viewModel(genres = FakeGenres(tv = tv))
        setContent { MuvissTheme(darkTheme = false) { MutedGenresScreen(vm, onBack = {}) } }
        waitForIdle()

        fun top(tag: String) = onNodeWithTag(tag).fetchSemanticsNode().positionInRoot.y
        fun available(id: String) = top(availableGenreTag(GenreOption(GenreKey(MediaType.TV, id), "", false)))
        fun muted(id: String) = top(mutedGenreTag(GenreOption(GenreKey(MediaType.TV, id), "", true)))

        // "Drama", "Guerra y política", "Infantil".
        assertTrue(available("18") < available("10768"))
        assertTrue(available("10768") < available("10762"))
        // "Noticias", "Reality", "Talk".
        assertTrue(muted("10763") < muted("10764"))
        assertTrue(muted("10764") < muted("10767"))
    }
}

class MutedGenresGoldenTest {
    private val original = Locale.getDefault()

    @BeforeTest
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @AfterTest
    fun tearDown() {
        Dispatchers.resetMain()
        Locale.setDefault(original)
    }

    private val state = MutedGenresUiState(
        loading = false,
        muted = listOf(
            GenreOption(GenreKey(MediaType.TV, "10767"), "Talk", true),
            GenreOption(GenreKey(MediaType.TV, "10763"), "News", true),
            GenreOption(GenreKey(MediaType.TV, "10764"), "Reality", true),
        ),
        available = listOf(
            GenreOption(GenreKey(MediaType.TV, "10767"), "Talk", true),
            GenreOption(GenreKey(MediaType.TV, "10763"), "News", true),
            GenreOption(GenreKey(MediaType.TV, "18"), "Drama", false),
        ),
        loadingAvailable = false,
    )

    @Composable
    private fun Frame(darkTheme: Boolean) {
        MuvissTheme(darkTheme = darkTheme) {
            GoldenSurface { MutedGenresPage(state, onToggle = {}, onBrowse = {}, onRetry = {}, onInSearchToggled = {}, onBack = {}) }
        }
    }

    @Test
    fun muted_genres() = runComposeUiTest {
        setContent { Frame(darkTheme = false) }
        waitForIdle()
        assertMatchesGolden("muted-genres-screen", tolerance = TOLERANCE)
    }

    @Test
    fun muted_genres_dark() = runComposeUiTest {
        setContent { Frame(darkTheme = true) }
        waitForIdle()
        assertMatchesGolden("muted-genres-screen-dark", tolerance = TOLERANCE)
    }

    @Test
    fun muted_genres_in_spanish() = runComposeUiTest {
        Locale.setDefault(Locale.forLanguageTag("es-ES"))
        setContent { Frame(darkTheme = false) }
        waitForIdle()
        assertMatchesGolden("muted-genres-screen-es", tolerance = TOLERANCE)
    }
}

/**
 * Text from edge to edge; same reasoning and headroom as `SETTINGS_TOLERANCE`.
 * The frame was redrawn with the top bar (#1226): CI has not measured it yet, so the next CI run is the check on
 * this number for it.
 */
private const val TOLERANCE = 0.04
