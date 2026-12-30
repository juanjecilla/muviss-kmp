@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.codingpit.muviss.feature.onboarding.ui

import com.codingpit.muviss.core.common.notifications.platformCanNotify
import com.codingpit.muviss.core.designsystem.component.TmdbKeyProblem
import com.codingpit.muviss.core.testing.FakeFeatureFlags
import com.codingpit.muviss.feature.settings.api.SaveTmdbKeyResult
import com.codingpit.muviss.feature.settings.api.TasteChoices
import com.codingpit.muviss.feature.settings.api.TasteItem
import com.codingpit.muviss.feature.settings.api.TasteKind
import com.codingpit.muviss.feature.settings.api.TmdbDataSource
import com.codingpit.muviss.models.MediaId
import com.codingpit.muviss.models.MediaSummary
import com.codingpit.muviss.models.MetadataError
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OnboardingViewModelTest {

    private val onboarding = FakeOnboardingApi()
    private val settings = FakeSettingsApi()
    private val key = FakeTmdbKeyApi()
    private val flags = FakeFeatureFlags()
    private val system = FakeSystemNotifications()
    private val taste = FakeTasteProfileApi()

    @BeforeTest
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @AfterTest
    fun tearDown() = Dispatchers.resetMain()

    private fun viewModel() = OnboardingViewModel(onboarding, settings, key, flags, system, taste)

    @Test
    fun the_alerts_page_needs_a_platform_that_notifies_and_the_key_page_needs_the_offer() {
        val everything = OnboardingPage.entries
        assertEquals(everything, pagesFor(canNotify = true, byokOffered = true, canBackUp = true))
        assertFalse(OnboardingPage.NOTIFICATIONS in pagesFor(canNotify = false, byokOffered = true, canBackUp = true))
        assertFalse(OnboardingPage.TMDB_KEY in pagesFor(canNotify = true, byokOffered = false, canBackUp = true))
        assertFalse(OnboardingPage.DEVICE_BACKUP in pagesFor(canNotify = true, byokOffered = true, canBackUp = false))
        assertEquals(
            listOf(OnboardingPage.WELCOME, OnboardingPage.LIBRARY, OnboardingPage.WATCH_NEXT, OnboardingPage.DISCOVER, OnboardingPage.IMPORT, OnboardingPage.DEVICE_BACKUP, OnboardingPage.MUTED_GENRES, OnboardingPage.TASTE, OnboardingPage.DONE),
            pagesFor(canNotify = false, byokOffered = false, canBackUp = true),
        )
    }

    @Test
    fun the_taste_page_comes_after_the_mutes_so_a_muted_genre_is_never_the_next_thing_offered() {
        val pages = pagesFor(canNotify = true, byokOffered = true, canBackUp = true)
        assertEquals(OnboardingPage.MUTED_GENRES, pages[pages.indexOf(OnboardingPage.TASTE) - 1])
        assertEquals(OnboardingPage.DONE, pages.last())
    }

    @Test
    fun more_services_offers_TMDB_s_catalogue_minus_what_the_page_already_shows() {
        val vm = viewModel()
        taste.catalogue = listOf(TasteChoices.services.first(), TasteItem(TasteKind.SERVICE, "2", "Apple TV Store"))

        vm.onMoreServices()

        assertTrue(vm.state.value.moreServicesOpen)
        assertEquals(listOf("2"), vm.state.value.moreServices.map { it.value })
    }

    @Test
    fun more_services_follows_likes_and_unlikes_after_the_catalogue_has_loaded() {
        val vm = viewModel()
        val appleTv = TasteItem(TasteKind.SERVICE, "2", "Apple TV Store")
        taste.catalogue = listOf(TasteChoices.services.first(), appleTv)
        vm.onMoreServices()
        assertEquals(listOf("2"), vm.state.value.moreServices.map { it.value })

        // Liking it moves it to the saved chips: it must leave the additional list, not appear in both.
        taste.liked.value = listOf(appleTv)
        assertEquals(listOf("2"), vm.state.value.savedServices.map { it.value })
        assertTrue(vm.state.value.moreServices.isEmpty())

        // Unliking it returns it to the additional list.
        taste.liked.value = emptyList()
        assertTrue(vm.state.value.savedServices.isEmpty())
        assertEquals(listOf("2"), vm.state.value.moreServices.map { it.value })
    }

    @Test
    fun more_services_asks_the_device_region_and_leaves_out_both_the_curated_and_the_saved_match_by_service() {
        settings.serviceRegion = "ES"
        val vm = viewModel()
        // Curated ES Amazon is 119 and the catalogue lists it as 9; Paramount+ saved as 531 is listed as 2303.
        taste.liked.value = listOf(TasteItem(TasteKind.SERVICE, "531", "Paramount+"))
        taste.catalogue = listOf(
            TasteItem(TasteKind.SERVICE, "119", "Amazon Prime Video"),
            TasteItem(TasteKind.SERVICE, "9", "Amazon Prime Video"),
            TasteItem(TasteKind.SERVICE, "531", "Paramount+"),
            TasteItem(TasteKind.SERVICE, "2303", "Paramount+"),
        )
        vm.onMoreServices()

        assertEquals("ES", taste.requestedRegion)
        assertTrue(vm.state.value.moreServices.isEmpty(), "both matches are already on the page: ${vm.state.value.moreServices}")
    }

    @Test
    fun a_service_already_saved_before_the_catalogue_loads_is_not_offered_twice() {
        val appleTv = TasteItem(TasteKind.SERVICE, "2", "Apple TV Store")
        taste.liked.value = listOf(appleTv)
        val vm = viewModel()
        taste.catalogue = listOf(appleTv)
        vm.onMoreServices()
        assertTrue(vm.state.value.moreServices.isEmpty())

        taste.liked.value = emptyList()
        assertEquals(listOf("2"), vm.state.value.moreServices.map { it.value })
    }

    @Test
    fun an_empty_catalogue_keeps_more_services_available_for_a_retry() {
        val vm = viewModel()
        taste.catalogue = emptyList()
        vm.onMoreServices()
        assertFalse(vm.state.value.moreServicesOpen)
        assertTrue(vm.state.value.moreServicesUnavailable)

        // The second ask finds the catalogue (connectivity came back): the list opens and the notice goes.
        taste.catalogue = listOf(TasteItem(TasteKind.SERVICE, "2", "Apple TV Store"))
        vm.onMoreServices()
        assertTrue(vm.state.value.moreServicesOpen)
        assertFalse(vm.state.value.moreServicesUnavailable)
        assertEquals(listOf("2"), vm.state.value.moreServices.map { it.value })
    }

    @Test
    fun the_taste_page_offers_the_services_of_the_device_region_not_the_US_list() {
        settings.serviceRegion = "ES"
        val ids = viewModel().state.value.services.map { it.value }

        assertEquals(TasteChoices.servicesFor("ES").map { it.value }, ids)
        // Amazon is 119 in Spain and 9 is not listed there (#1298).
        assertTrue("119" in ids)
        assertFalse("9" in ids)
    }

    @Test
    fun the_taste_page_shows_what_is_already_liked_and_writes_each_tap_straight_away() = runTest {
        val vm = viewModel()
        val movies = TasteChoices.formats.first()
        taste.liked.value = listOf(movies)
        assertEquals(setOf(movies.id), vm.state.value.likedTaste)

        val netflix = TasteChoices.services.first()
        vm.onTasteToggled(netflix, liked = true)
        assertEquals(listOf(netflix to true), taste.writes)
        assertTrue(netflix.id in vm.state.value.likedTaste)

        vm.onTasteToggled(netflix, liked = false)
        assertEquals(listOf(netflix to true, netflix to false), taste.writes)
        assertFalse(netflix.id in vm.state.value.likedTaste)
        assertTrue(movies.id in vm.state.value.likedTaste)
    }

    @Test
    fun a_saved_legacy_id_the_region_lists_under_another_id_reads_through_that_chip() = runTest {
        // Paramount+ was saved as 531 before the US list moved it to 2303 (#1285). It is the same service, so the
        // 2303 chip reads as liked and is not offered a second time.
        val legacy = TasteItem(TasteKind.SERVICE, "531", "Paramount+")
        taste.liked.value = listOf(legacy)
        val vm = viewModel()

        assertEquals(setOf("SERVICE:531", "SERVICE:2303"), vm.state.value.likedTaste)
        assertTrue(vm.state.value.savedServices.isEmpty())
        assertFalse(TasteChoices.services.any { it.id == legacy.id }, "the fixed list is unchanged by a saved choice")

        val chip = vm.state.value.services.single { it.id == "SERVICE:2303" }
        vm.onTasteToggled(chip, liked = false)
        assertEquals(listOf(legacy to false), taste.writes, "unliking the chip clears the saved legacy row")
    }

    @Test
    fun a_saved_service_no_region_list_covers_is_offered_after_the_list_and_can_be_unliked() = runTest {
        val movistar = TasteItem(TasteKind.SERVICE, "2241", "Movistar Plus+")
        taste.liked.value = listOf(movistar)
        val vm = viewModel()

        assertEquals(listOf(movistar), vm.state.value.savedServices)
        assertTrue(movistar.id in vm.state.value.likedTaste)

        vm.onTasteToggled(movistar, liked = false)
        assertEquals(listOf(movistar to false), taste.writes)
    }

    @Test
    fun a_saved_service_with_a_zero_padded_id_keeps_its_own_chip_selected_and_unlikes_that_row() = runTest {
        // A restored row keeps its stored value ("02241"). The expanded region ids alone would leave the chip for
        // that stored id unselected, so the stored id must read as liked too.
        val padded = TasteItem(TasteKind.SERVICE, "02241", "Movistar Plus+")
        taste.liked.value = listOf(padded)
        val vm = viewModel()

        assertTrue(padded.id in vm.state.value.likedTaste, "the stored id reads as liked")
        assertTrue("SERVICE:2241" in vm.state.value.likedTaste, "and so does the normalised region id")
        assertEquals(listOf(padded), vm.state.value.savedServices)

        vm.onTasteToggled(padded, liked = false)
        assertEquals(listOf(padded to false), taste.writes, "unliking the selected chip clears the stored row")
    }

    @Test
    fun a_german_first_run_offers_the_german_list_and_a_saved_us_paramount_reads_through_the_german_chip() = runTest {
        settings.serviceRegion = "DE"
        val usParamount = TasteItem(TasteKind.SERVICE, "2303", "Paramount+")
        taste.liked.value = listOf(usParamount)
        val vm = viewModel()

        assertEquals(TasteChoices.servicesFor("DE").map { it.id }, vm.state.value.services.map { it.id })
        assertTrue(vm.state.value.savedServices.isEmpty(), "531 is the German chip for the same service")
        assertTrue("SERVICE:531" in vm.state.value.likedTaste)
    }

    @Test
    fun a_saved_service_in_the_fixed_list_is_not_offered_twice() = runTest {
        taste.liked.value = listOf(TasteChoices.services.first())
        val vm = viewModel()

        assertTrue(vm.state.value.savedServices.isEmpty())
        assertEquals(setOf(TasteChoices.services.first().id), vm.state.value.likedTaste)
    }

    @Test
    fun it_starts_on_the_welcome_page_and_always_ends_on_done() = runTest {
        val state = viewModel().state.value
        assertEquals(OnboardingPage.WELCOME, state.page)
        assertTrue(state.isFirst)
        assertEquals(OnboardingPage.DONE, state.pages.last())
    }

    @Test
    fun the_key_page_appears_only_when_the_app_offers_a_key() = runTest {
        assertFalse(OnboardingPage.TMDB_KEY in viewModel().state.value.pages)

        flags.byokEnabled.value = true
        assertTrue(OnboardingPage.TMDB_KEY in viewModel().state.value.pages)
    }

    @Test
    fun next_and_back_move_one_page_and_stop_at_the_ends() = runTest {
        val vm = viewModel()
        vm.back()
        assertEquals(0, vm.state.value.index, "back from the first page stays put")

        vm.next()
        vm.next()
        assertEquals(2, vm.state.value.index)
        vm.back()
        assertEquals(1, vm.state.value.index)

        repeat(vm.state.value.pages.size + 3) { vm.next() }
        assertTrue(vm.state.value.isLast, "next from the last page stays put")
    }

    @Test
    fun skipping_from_the_first_page_completes_without_touching_any_setting() = runTest {
        val vm = viewModel()
        var finished = false
        vm.finish { finished = true }

        assertTrue(finished)
        assertEquals(1, onboarding.completions)
        assertFalse(settings.notifications.value, "skip must not turn anything on")
        assertEquals(TmdbDataSource.MUVISS, key.source.value)
    }

    @Test
    fun finishing_waits_for_a_backup_choice_still_being_written() = runTest {
        val vm = viewModel()
        val gate = CompletableDeferred<Unit>()
        settings.deviceBackupGate = gate
        var finished = false

        vm.onDeviceBackupToggled(true)
        vm.finish { finished = true }

        assertFalse(finished, "leaving would cancel the write still in flight")
        gate.complete(Unit)
        assertTrue(finished)
        assertTrue(settings.deviceBackup.value)
    }

    @Test
    fun a_bundled_genre_chip_is_written_as_the_same_taste_item_settings_writes() = runTest {
        val vm = viewModel()
        val drama = TasteChoices.tvGenres.first { it.value == "tv:18" }
        val film = TasteChoices.movieGenres.first { it.value == "movie:28" }

        vm.onTasteToggled(drama, liked = true)
        vm.onTasteToggled(film, liked = true)

        assertEquals(listOf(drama to true, film to true), taste.writes, "no catalogue is needed: the chips write straight away")
        assertEquals("GENRE:tv:18", drama.id)
        assertTrue(drama.id in vm.state.value.likedTaste)
    }

    @Test
    fun a_service_saved_under_another_regions_id_reads_as_liked_and_unlikes_that_row() = runTest {
        val amazonUs = TasteItem(TasteKind.SERVICE, "9", "Amazon Prime Video")
        taste.liked.value = listOf(amazonUs)
        val vm = viewModel()
        val amazonEs = TasteChoices.servicesFor("ES").first { it.value == "119" }

        assertTrue(amazonEs.id in vm.state.value.likedTaste, "the chip for the same service reads as liked")
        vm.onTasteToggled(amazonEs, liked = false)

        assertEquals(listOf(amazonUs to false), taste.writes, "the saved row is the one cleared, not a row for the chip's own id")
    }

    @Test
    fun finishing_waits_for_a_taste_chip_still_being_written() = runTest {
        val vm = viewModel()
        val gate = CompletableDeferred<Unit>()
        taste.gate = gate
        var finished = false

        vm.onTasteToggled(TasteChoices.services.first(), liked = true)
        vm.finish { finished = true }

        assertFalse(finished, "leaving would cancel the chip still in flight")
        gate.complete(Unit)
        assertTrue(finished)
        assertEquals(1, taste.writes.size)
    }

    @Test
    fun closing_a_replay_waits_for_a_taste_chip_still_being_written_and_leaves_the_introduction_pending() = runTest {
        val vm = viewModel()
        val gate = CompletableDeferred<Unit>()
        taste.gate = gate
        var left = false

        vm.onTasteToggled(TasteChoices.services.first(), liked = true)
        vm.close { left = true }

        assertFalse(left, "leaving pops the page and would cancel the chip still in flight")
        gate.complete(Unit)
        assertTrue(left)
        assertEquals(1, taste.writes.size)
        assertFalse(onboarding.completed.value, "closing a replay does not mark the introduction completed")
    }

    @Test
    fun a_close_that_leaves_the_page_on_screen_reopens_it_for_writes() = runTest {
        // Leaving may not remove this page (another screen can be on top), so the page must not stay inert.
        val vm = viewModel()
        vm.close {}
        val item = TasteChoices.services.first()
        vm.onTasteToggled(item, liked = true)
        advanceUntilIdle()
        assertEquals(1, taste.writes.size, "a page still showing after Close takes its taps again")
    }

    @Test
    fun a_taste_chip_ignores_taps_while_its_own_write_is_in_flight() = runTest {
        val vm = viewModel()
        val gate = CompletableDeferred<Unit>()
        taste.gate = gate
        val netflix = TasteChoices.services.first()

        vm.onTasteToggled(netflix, liked = true)
        vm.onTasteToggled(netflix, liked = true)

        assertEquals(setOf(netflix.id), vm.state.value.tastePending, "the chip is disabled until its write lands")
        gate.complete(Unit)
        assertEquals(listOf(netflix to true), taste.writes, "a second tap must not queue a second write")
        assertTrue(vm.state.value.tastePending.isEmpty())
    }

    @Test
    fun once_finishing_starts_no_new_write_is_accepted_and_the_wait_covers_the_old_ones() = runTest {
        val vm = viewModel()
        val gate = CompletableDeferred<Unit>()
        taste.gate = gate
        var finished = false

        vm.onTasteToggled(TasteChoices.services.first(), liked = true)
        vm.finish { finished = true }
        vm.onTasteToggled(TasteChoices.services[1], liked = true)
        vm.onNotificationsToggled(true)

        assertFalse(finished, "the write accepted before finishing is still in flight")
        gate.complete(Unit)
        assertTrue(finished)
        assertEquals(1, taste.writes.size, "the write accepted after finishing is refused")
        assertFalse(settings.notifications.value, "alerts cannot be turned on once the page is closing")
    }

    @Test
    fun finishing_twice_completes_the_introduction_once() = runTest {
        val vm = viewModel()
        vm.finish {}
        vm.finish {}
        advanceUntilIdle()

        assertEquals(1, onboarding.completions)
    }

    @Test
    fun taste_is_the_last_page_before_done_on_every_platform() {
        for (notify in listOf(true, false)) {
            for (byok in listOf(true, false)) {
                for (backup in listOf(true, false)) {
                    val pages = pagesFor(notify, byok, backup)
                    val where = "notify=$notify byok=$byok backup=$backup"
                    assertEquals(OnboardingPage.TASTE, pages[pages.size - 2], where)
                    assertEquals(OnboardingPage.DONE, pages.last(), where)
                }
            }
        }
    }

    @Test
    fun skipping_keeps_what_an_earlier_page_already_wrote() = runTest {
        val vm = viewModel()
        vm.onNotificationsToggled(true)
        vm.finish {}

        assertTrue(settings.notifications.value, "each page writes as it is changed, so skip has nothing to undo")
        assertEquals(1, onboarding.completions)
    }

    @Test
    fun turning_alerts_on_goes_through_settings_and_a_refusal_is_explained() = runTest {
        val vm = viewModel()
        vm.onNotificationsToggled(true)
        assertTrue(vm.state.value.notificationsEnabled)
        assertFalse(vm.state.value.notificationsDenied)

        settings.notifications.value = false
        settings.osAnswer = false
        vm.onNotificationsToggled(true)
        assertFalse(vm.state.value.notificationsEnabled, "the switch must not read on for an alert that cannot arrive")
        assertTrue(vm.state.value.notificationsDenied)
    }

    @Test
    fun the_blocked_note_can_open_the_system_settings() = runTest {
        viewModel().openSystemNotificationSettings()
        assertEquals(1, system.opened)
    }

    @Test
    fun a_saved_key_is_reported_done_and_a_failed_one_is_a_problem() = runTest {
        val vm = viewModel()
        var done = false
        vm.saveKey("a".repeat(32)) { done = true }
        assertTrue(done)
        assertEquals(TmdbDataSource.YOURS, vm.state.value.keySource)
        assertNull(vm.state.value.keyProblem)

        key.result = SaveTmdbKeyResult.REJECTED
        done = false
        vm.saveKey("b".repeat(32)) { done = true }
        assertFalse(done)
        assertEquals(TmdbKeyProblem.REJECTED, vm.state.value.keyProblem)

        vm.dismissKeyProblem()
        assertNull(vm.state.value.keyProblem)
    }

    @Test
    fun a_key_erased_mid_check_shows_no_error_and_is_not_reported_as_saved() = runTest {
        val vm = viewModel()
        key.result = SaveTmdbKeyResult.ERASED
        var done = false
        vm.saveKey("a".repeat(32)) { done = true }
        assertNull(vm.state.value.keyProblem, "an erase is not a failed check, so there is no error to show")
        assertFalse(done, "a key that was not kept is not reported as saved")
        assertFalse(vm.state.value.keyChecking, "the dialog must be released after an erase")
        assertEquals(TmdbDataSource.MUVISS, vm.state.value.keySource, "an erased key must not become the one in use")
    }

    @Test
    fun a_store_failure_releases_the_key_dialog_with_a_problem() = runTest {
        val vm = viewModel()
        key.failure = IllegalStateException("keychain unavailable")
        var done = false
        vm.saveKey("a".repeat(32)) { done = true }
        assertFalse(vm.state.value.keyChecking, "a thrown save must not leave the dialog locked")
        assertEquals(TmdbKeyProblem.COULD_NOT_CHECK, vm.state.value.keyProblem)
        assertFalse(done)
    }

    @Test
    fun going_back_to_muvisss_key_clears_the_own_one() = runTest {
        val vm = viewModel()
        vm.saveKey("a".repeat(32)) {}
        vm.useMuvissKey {}
        assertEquals(TmdbDataSource.MUVISS, vm.state.value.keySource)
    }

    @Test
    fun the_platform_decides_whether_the_alerts_page_exists() = runTest {
        assertEquals(platformCanNotify, OnboardingPage.NOTIFICATIONS in viewModel().state.value.pages)
    }

    @Test
    fun the_genre_page_opens_on_the_shipped_defaults() = runTest {
        val vm = viewModel()
        advanceUntilIdle()

        assertEquals(setOf(MutedGenreChoice.TALK, MutedGenreChoice.NEWS, MutedGenreChoice.REALITY), vm.state.value.mutedGenres)
    }

    @Test
    fun a_genre_switch_writes_through_settings_as_it_is_flipped() = runTest {
        val vm = viewModel()
        advanceUntilIdle()

        vm.onGenreMutedToggled(MutedGenreChoice.TALK, muted = false)
        vm.onGenreMutedToggled(MutedGenreChoice.SOAP, muted = true)
        advanceUntilIdle()

        assertEquals(setOf(MutedGenreChoice.NEWS, MutedGenreChoice.REALITY, MutedGenreChoice.SOAP), vm.state.value.mutedGenres)
    }

    @Test
    fun posters_fill_in_when_the_network_supplies_them() = runTest {
        settings.examples["10767"] = listOf(MediaSummary(MediaId.tmdbTv("1"), "Kimmel", posterUrl = "https://image/1.jpg"), MediaSummary(MediaId.tmdbTv("2"), "No poster"))
        val vm = viewModel()
        advanceUntilIdle()

        assertEquals(listOf("https://image/1.jpg"), vm.state.value.genrePosters[MutedGenreChoice.TALK])
        assertEquals(null, vm.state.value.genrePosters[MutedGenreChoice.NEWS])
    }

    @Test
    fun a_failed_poster_lookup_leaves_the_page_working_on_its_text_examples() = runTest {
        // Offline or no key: this is expected, and it must neither crash the flow nor surface an error.
        settings.examplesFailure = MetadataError.Offline()
        val vm = viewModel()
        advanceUntilIdle()

        assertEquals(emptyMap(), vm.state.value.genrePosters)
        assertEquals(OnboardingPage.WELCOME, vm.state.value.page)
    }

    @Test
    fun skipping_from_the_genre_page_keeps_what_was_switched() = runTest {
        val vm = viewModel()
        advanceUntilIdle()
        vm.onGenreMutedToggled(MutedGenreChoice.REALITY, muted = false)
        advanceUntilIdle()

        var finished = false
        vm.finish { finished = true }
        advanceUntilIdle()

        assertTrue(finished)
        assertEquals(setOf(MutedGenreChoice.TALK, MutedGenreChoice.NEWS), vm.state.value.mutedGenres)
    }

    @Test
    fun the_backup_switch_writes_the_setting_and_reads_it_back_off_by_default() {
        // Given a fresh introduction, the backup switch starts off: the OS backs nothing up until the person asks
        val viewModel = viewModel()
        assertFalse(viewModel.state.value.deviceBackupEnabled)

        // When the person turns it on on the backup page
        viewModel.onDeviceBackupToggled(true)

        // Then the setting is written and the page reflects it
        assertTrue(settings.deviceBackup.value)
        assertTrue(viewModel.state.value.deviceBackupEnabled)
    }
}
