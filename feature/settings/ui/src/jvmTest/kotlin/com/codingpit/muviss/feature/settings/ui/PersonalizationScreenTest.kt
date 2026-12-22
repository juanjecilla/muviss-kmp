@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.codingpit.muviss.feature.settings.ui

import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.rememberNavController
import com.codingpit.muviss.core.designsystem.theme.MuvissTheme
import com.codingpit.muviss.core.testing.FakeFeatureFlags
import com.codingpit.muviss.feature.settings.api.SaveTmdbKeyResult
import com.codingpit.muviss.feature.settings.api.TmdbDataSource
import com.codingpit.muviss.feature.settings.api.TmdbKeyApi
import com.codingpit.muviss.feature.settings.domain.AppSettings
import com.codingpit.muviss.feature.settings.domain.ClearTmdbKeyUseCase
import com.codingpit.muviss.feature.settings.domain.GenreCatalog
import com.codingpit.muviss.feature.settings.domain.LoadGenresUseCase
import com.codingpit.muviss.feature.settings.domain.ObserveSettingsUseCase
import com.codingpit.muviss.feature.settings.domain.ObserveTmdbDataSourceUseCase
import com.codingpit.muviss.feature.settings.domain.SaveTmdbKeyUseCase
import com.codingpit.muviss.feature.settings.domain.SetShelfCategoryShownUseCase
import com.codingpit.muviss.feature.settings.domain.SettingsRepository
import com.codingpit.muviss.models.Genre
import com.codingpit.muviss.models.MediaSummary
import com.codingpit.muviss.models.MediaType
import com.codingpit.muviss.models.ShelfCategory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.koin.compose.KoinIsolatedContext
import org.koin.core.module.dsl.viewModel
import org.koin.dsl.koinApplication
import org.koin.dsl.module
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Settings > Personalization (EPIC 56, #1134): the rows that shape suggestions, and how Settings reaches them. */
class PersonalizationScreenTest {

    @BeforeTest
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @AfterTest
    fun tearDown() = Dispatchers.resetMain()

    @Test
    fun the_muted_genres_row_shows_how_many_are_muted_and_opens_them() = runComposeUiTest {
        var opened = false
        showPersonalization(onOpenMutedGenres = { opened = true })

        onNodeWithText("3 muted").assertExists()
        onNodeWithText("Muted genres").performClick()

        assertTrue(opened)
    }

    @Test
    fun the_search_switch_is_stored() = runComposeUiTest {
        val repository = FakeRepository()
        showPersonalization(repository)

        onNodeWithText("Also hide in search").assertIsOff().performClick()
        waitForIdle()

        assertTrue(repository.settings.value.mutedGenresInSearch)
        onNodeWithText("Also hide in search").assertIsOn()
    }

    @Test
    fun every_category_of_shelf_has_a_switch_that_is_on_until_the_person_says_otherwise() = runComposeUiTest {
        val repository = FakeRepository()
        showPersonalization(repository)

        listOf("Seasonal", "Our picks", "Spotlight", "Charts", "For you", "Genres", "Popular").forEach { onNodeWithText(it).assertIsOn() }
        onNodeWithText("For you").performScrollTo().performClick()
        waitForIdle()
        onNodeWithText("For you").assertIsOff()
        assertEquals(setOf(ShelfCategory.FOR_YOU), repository.settings.value.hiddenShelfCategories)

        onNodeWithText("For you").performClick()
        waitForIdle()
        assertEquals(emptySet(), repository.settings.value.hiddenShelfCategories)
    }

    @Test
    fun settings_that_failed_to_load_show_an_error_and_no_switch_until_a_retry_works() = runComposeUiTest {
        val working = FakeRepository(AppSettings(mutedGenresInSearch = true))
        var broken = true
        val repository = object : SettingsRepository by working {
            override fun observeSettings(): Flow<AppSettings> = flow {
                check(!broken) { "no settings" }
                emit(working.settings.value)
            }
        }
        setContent { MuvissTheme(darkTheme = false) { Screen(personalization(repository)) } }
        waitForIdle()
        onNodeWithText("Also hide in search").assertDoesNotExist()

        broken = false
        onNodeWithText("Retry").performClick()
        waitForIdle()

        onNodeWithText("Also hide in search").assertIsOn()
    }

    @Test
    fun your_taste_comes_after_the_result_row_and_opens_the_editor() = runComposeUiTest {
        var opened = false
        showPersonalization(onOpenTasteProfile = { opened = true })

        val result = onNodeWithText("Result").fetchSemanticsNode().positionInRoot.y
        val taste = onNodeWithTag(TASTE_PROFILE_ROW_TAG).fetchSemanticsNode().positionInRoot.y
        assertTrue(result < taste, "Your taste must come after the What's next? rows")
        onNodeWithTag(TASTE_PROFILE_ROW_TAG).performScrollTo().performClick()

        assertTrue(opened)
    }

    @Test
    fun settings_keeps_one_row_for_what_moved() = runComposeUiTest {
        var opened = false
        val settings = settingsViewModel(FakeRepository())
        setContent {
            MuvissTheme(darkTheme = false) {
                SettingsScreen(settings, {}, {}, {}, onOpenPersonalization = { opened = true })
            }
        }
        waitForIdle()

        onNodeWithText("Muted genres").assertDoesNotExist()
        onNodeWithTag(TASTE_PROFILE_ROW_TAG).assertDoesNotExist()
        onNodeWithTag(NEXT_PICK_PROMPT_TAG).assertDoesNotExist()
        onNodeWithTag(PERSONALIZATION_ROW_TAG).performScrollTo().performClick()

        assertTrue(opened)
    }

    @Test
    fun the_graph_goes_from_settings_through_personalization_to_muted_genres_and_back() = runComposeUiTest {
        val koin = koinApplication { modules(navigationModule()) }
        setContent {
            MuvissTheme(darkTheme = false) {
                KoinIsolatedContext(koin) {
                    val navController = rememberNavController()
                    NavHost(navController, startDestination = SettingsRoute) {
                        settingsSection(navController, onOpenTriage = {})
                    }
                }
            }
        }
        waitForIdle()

        onNodeWithTag(PERSONALIZATION_ROW_TAG).performScrollTo().performClick()
        waitForIdle()
        onNodeWithText("Muted genres").performClick()
        waitForIdle()
        onNodeWithTag(MUTED_GENRES_LIST_TAG).assertExists()

        onNodeWithContentDescription("Back").performClick()
        waitForIdle()
        onNodeWithTag(TASTE_PROFILE_ROW_TAG).assertExists()
        onNodeWithContentDescription("Back").performClick()
        waitForIdle()
        onNodeWithTag(PERSONALIZATION_ROW_TAG).assertExists()
        koin.close()
    }

    private fun navigationModule() = module {
        val repository = FakeRepository()
        val flags = FakeFeatureFlags()
        val keys = object : TmdbKeyApi {
            override fun observeSource(): Flow<TmdbDataSource> = flowOf(TmdbDataSource.MUVISS)
            override suspend fun save(raw: String) = SaveTmdbKeyResult.SAVED
            override suspend fun clear() = Unit
        }
        val genres = object : GenreCatalog {
            override suspend fun genres(type: MediaType) = Result.success(emptyList<Genre>())
            override suspend fun examples(type: MediaType, genreId: String, limit: Int) = Result.success(emptyList<MediaSummary>())
        }
        viewModel { settingsViewModel(repository, flags = flags) }
        viewModel { TmdbKeyViewModel(ObserveTmdbDataSourceUseCase(keys), flags, SaveTmdbKeyUseCase(keys), ClearTmdbKeyUseCase(keys)) }
        viewModel { personalization(repository) }
        viewModel { NextPickSettingsViewModel(flags, FakeNextPickPreferences()) }
        viewModel { MutedGenresViewModel(ObserveSettingsUseCase(repository), settingsActions(repository), LoadGenresUseCase(genres)) }
    }

    private fun ComposeUiTest.showPersonalization(
        repository: FakeRepository = FakeRepository(),
        onOpenMutedGenres: () -> Unit = {},
        onOpenTasteProfile: () -> Unit = {},
    ) {
        // Built once, outside composition, so a recomposition cannot rebuild a view model and reset its state.
        val viewModel = personalization(repository)
        setContent { MuvissTheme(darkTheme = false) { Screen(viewModel, onOpenMutedGenres, onOpenTasteProfile) } }
        waitForIdle()
    }
}

internal fun personalization(repository: SettingsRepository) = PersonalizationViewModel(ObserveSettingsUseCase(repository), settingsActions(repository), SetShelfCategoryShownUseCase(repository))

@androidx.compose.runtime.Composable
private fun Screen(
    viewModel: PersonalizationViewModel,
    onOpenMutedGenres: () -> Unit = {},
    onOpenTasteProfile: () -> Unit = {},
) {
    val nextPick = androidx.compose.runtime.remember { NextPickSettingsViewModel(FakeFeatureFlags(), FakeNextPickPreferences()) }
    PersonalizationScreen(viewModel, nextPick, onBack = {}, onOpenMutedGenres = onOpenMutedGenres, onOpenTasteProfile = onOpenTasteProfile)
}
