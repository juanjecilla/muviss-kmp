@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class, coil3.annotation.ExperimentalCoilApi::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.codingpit.muviss.storeshot

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.SkikoComposeUiTest
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.compose.ui.test.v2.runSkikoComposeUiTest
import androidx.compose.ui.unit.Density
import coil3.asImage
import coil3.compose.AsyncImagePreviewHandler
import coil3.compose.LocalAsyncImagePreviewHandler
import com.codingpit.muviss.MuvissApp
import com.codingpit.muviss.core.common.remoteconfig.DefaultsRemoteConfig
import com.codingpit.muviss.core.common.remoteconfig.RemoteConfig
import com.codingpit.muviss.core.common.remoteconfig.RemoteValues
import com.codingpit.muviss.core.common.secrets.InMemorySecretStore
import com.codingpit.muviss.core.common.secrets.SecretStore
import com.codingpit.muviss.core.database.DatabaseDriverFactory
import com.codingpit.muviss.core.network.MetadataProvider
import com.codingpit.muviss.core.sync.SyncAvailability
import com.codingpit.muviss.di.appModules
import com.codingpit.muviss.di.dropSharedSingletons
import com.codingpit.muviss.feature.collection.api.CollectionApi
import com.codingpit.muviss.feature.onboarding.api.OnboardingApi
import com.codingpit.muviss.feature.profile.domain.ProfileRepository
import com.codingpit.muviss.feature.progress.api.ProgressApi
import com.codingpit.muviss.feature.settings.domain.AppTheme
import com.codingpit.muviss.feature.settings.domain.SettingsRepository
import com.codingpit.muviss.models.EpisodeId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.koin.core.Koin
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import java.io.File
import java.util.Locale
import javax.imageio.ImageIO
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * StoreShot (EPIC 33, #76, #168): the Play screenshots and the landing's
 * screenshots, rendered from the real app rather than captured by hand.
 *
 * The real Koin graph runs over a temp database seeded through the real APIs,
 * with [StoreShotCatalog] as the only metadata source, and the real
 * `MuvissApp()` is driven through its bottom bar at a phone's size and
 * density (1080x1920 px at 2.625x, i.e. 411dp wide — the phone layout).
 * Posters come from [StoreShotPosters] through Coil's preview handler, which
 * is why the content runs with `LocalInspectionMode` on.
 *
 * Off by default; it writes into the repository:
 *
 *   ./gradlew :app:shared:jvmTest --tests '*StoreShotTest*' -Pstoreshot
 *
 * - `fastlane/metadata/android/<locale>/images/phoneScreenshots/` — Play, en-US and es-ES, light
 * - `website/public/screenshots/<name>-{light,dark}.png` — the landing, English
 *
 * 9:16, because Play refuses a screenshot whose long side is over twice the short one.
 */
class StoreShotTest {

    private val enabled = System.getProperty("muviss.storeshot") == "true"

    /** #1863: a key in `local.properties` must not let a served flag change the store images. */
    @Test
    fun the_graph_serves_fixed_defaults_never_live_remote_config() {
        val koin = startGraph(StoreShotCatalog(System.currentTimeMillis() / DAY_MS))
        try {
            val remote = koin.get<RemoteConfig>()
            assertTrue(remote is DefaultsRemoteConfig, "RemoteConfig was ${remote::class.simpleName}")
            assertEquals(RemoteValues(byokEnabled = false), remote.values.value)
        } finally {
            stopKoin()
        }
    }

    @Test
    fun render_the_store_and_landing_screenshots() {
        if (!enabled) return
        val today = System.currentTimeMillis() / DAY_MS
        val catalog = StoreShotCatalog(today)
        val koin = startGraph(catalog)
        val defaultLocale = Locale.getDefault()
        // viewModelScope runs on Main, which a test JVM has no platform
        // dispatcher for; the other UI suites install one the same way.
        Dispatchers.setMain(UnconfinedTestDispatcher())
        try {
            runBlocking { seed(koin, catalog, today) }
            // Play takes the light set per listing locale; the dark English set is the
            // landing's (see write()). Spanish since EPIC 31 (#74) localized the screens.
            for ((locale, dark) in listOf("en-US" to false, "en-US" to true, "es-ES" to false)) {
                runBlocking { koin.get<SettingsRepository>().setTheme(if (dark) AppTheme.DARK else AppTheme.LIGHT) }
                Locale.setDefault(Locale.forLanguageTag(locale))
                shootAll(catalog, locale, dark)
            }
        } finally {
            Locale.setDefault(defaultLocale)
            stopKoin()
            Dispatchers.resetMain()
        }
    }

    /** The phone set, plus the tablet sets for Play (#381) and the App Store's device classes (#425): light, per listing locale. */
    private fun shootAll(catalog: StoreShotCatalog, locale: String, dark: Boolean) {
        shoot(catalog, locale, dark)
        if (!dark) Device.EXTRA.forEach { shoot(catalog, locale, dark, it) }
    }

    private fun startGraph(catalog: StoreShotCatalog): Koin {
        // Before anything is resolved: a cached singleton belongs to whichever graph resolved it first (#1130).
        dropSharedSingletons()
        val directory = createTempDirectory("muviss-storeshot").toFile()
        return startKoin {
            modules(
                appModules + module {
                    single { DatabaseDriverFactory(directory) }
                    single<SecretStore> { InMemorySecretStore() }
                    // Overrides networkModule's TmdbProvider: nothing reaches TMDB.
                    single<MetadataProvider> { catalog.provider() }
                    // The release build's gate: sync and co-watch are paid and
                    // compiled out of v1 (ADR 0018, ADR 0024), so the store must
                    // never show their UI — even when this machine's
                    // local.properties turns sync on for development.
                    single<SyncAvailability> { SyncAvailability { false } }
                    // Fixed defaults, not whatever local.properties' ConfigCat key serves
                    // or compiles in: a remote flag must not change the store images (#1863).
                    single<RemoteConfig> { DefaultsRemoteConfig(RemoteValues(byokEnabled = false)) }
                },
            )
        }.koin
    }

    private suspend fun seed(koin: Koin, c: StoreShotCatalog, today: Long) {
        val collection = koin.get<CollectionApi>()
        val progress = koin.get<ProgressApi>()
        for (title in c.library) collection.add(c.details(title.id))

        fun seasons(title: StoreShotCatalog.Title) = c.details(title.id).seasons

        // Watching: complete seasons, then part of the current one.
        suspend fun watchUpTo(title: StoreShotCatalog.Title, fullSeasons: Int, episodesIntoNext: Int) {
            val all = seasons(title)
            all.take(fullSeasons).forEach { progress.markSeasonAiredSeen(it, today) }
            all.getOrNull(fullSeasons)?.episodes?.take(episodesIntoNext)?.forEach { progress.setEpisodeSeen(it.id, true) }
        }
        watchUpTo(c.lighthouse, fullSeasons = 1, episodesIntoNext = 4)
        watchUpTo(c.northbound, fullSeasons = 2, episodesIntoNext = 2)
        watchUpTo(c.orchard, fullSeasons = 0, episodesIntoNext = 5)
        progress.markShowAiredSeen(seasons(c.paperMoons), today)
        progress.markShowAiredSeen(seasons(c.glassHarbor), today)
        listOf(c.copperSky, c.smallHours, c.winterSignal).forEach { progress.setMovieWatched(it.id, true) }

        // A few rewatches, so "Most rewatched" and the plays have something to show.
        seasons(c.glassHarbor).first().episodes.take(3).forEach { progress.recordPlay(it.id) }
        progress.recordPlay(EpisodeId(c.paperMoons.id, 1, 1))

        // A fresh database starts on the introduction (EPIC 47); the store images show the app itself.
        koin.get<OnboardingApi>().markCompleted()
        koin.get<ProfileRepository>().setDisplayName("Alex")
        collection.setFavorite(c.lighthouse.id, true)
        collection.setFavorite(c.glassHarbor.id, true)
        mapOf(c.glassHarbor to 9, c.paperMoons to 9, c.copperSky to 8, c.smallHours to 7, c.lighthouse to 8)
            .forEach { (title, rating) -> collection.setRating(title.id, rating) }
    }

    private fun shoot(catalog: StoreShotCatalog, locale: String, dark: Boolean, device: Device = Device.PHONE) = runSkikoComposeUiTest(
        size = Size(device.widthPx.toFloat(), device.heightPx.toFloat()),
        density = Density(device.density),
    ) {
        val posters = AsyncImagePreviewHandler { request ->
            val name = request.data.toString().substringAfterLast(StoreShotCatalog.POSTER_PREFIX, "")
            val titles = catalog.library + catalog.freshTitles
            val index = titles.indexOfFirst { name.isNotEmpty() && it.summary.posterUrl?.contains(name) == true }
            StoreShotPosters.render(titles.getOrNull(index)?.summary?.title ?: "Muviss", index.coerceAtLeast(0)).asImage()
        }
        setContent {
            CompositionLocalProvider(LocalInspectionMode provides true, LocalAsyncImagePreviewHandler provides posters) {
                MuvissApp()
            }
        }
        val nav = COPY.getValue(locale.substringBefore('-'))
        val shots = mutableListOf<Pair<String, java.awt.image.BufferedImage>>()
        fun capture(name: String) {
            // A dialog or popup is a second root: onRoot() would throw, and a
            // shot taken around one would be the wrong store image (#231).
            settle { onAllNodes(isRoot()).fetchSemanticsNodes().size == 1 }
            // The test pointer stays where it last touched, and whatever is
            // under it draws a hover layer: a store image showed a nav tab
            // and an episode row lit up that nobody was pointing at.
            waitForOneRoot()
            onRoot().performMouseInput { moveTo(androidx.compose.ui.geometry.Offset(-10f, -10f)) }
            settle { true }
            // settle advanced the clock, and a popup can arrive in that time.
            waitForOneRoot()
            shots += name to onRoot().captureToImage().toAwtImage()
        }

        settle { onAllNodes(hasText(nav.fillLibrary)).fetchSemanticsNodes().isNotEmpty() }
        capture("discover")

        tab(nav.library)
        settle { onAllNodes(hasText(nav.watching, substring = true) and hasClickAction()).fetchSemanticsNodes().isNotEmpty() }
        onAllNodes(hasText(nav.watching, substring = true) and hasClickAction())[0].performClick()
        settle { onAllNodes(hasContentDescription(catalog.lighthouse.summary.title)).fetchSemanticsNodes().isNotEmpty() }
        capture("library")

        // The card merges its poster and title into one clickable node.
        val lighthouse = catalog.lighthouse.summary.title
        onAllNodes(hasClickAction() and (hasContentDescription(lighthouse) or hasText(lighthouse) or hasAnyDescendantDescribed(lighthouse)))[0].performClick()
        settle { onAllNodes(hasTestTag("detailList")).fetchSemanticsNodes().isNotEmpty() }
        // Detail is a lazy list (EPIC 28): rows off screen are not composed, so
        // it is scrolled by item key rather than to a node. Detail opens the
        // season the user is in the middle of, but only from the progress loaded
        // when it first composed, so Season 1 can be open or closed by timing
        // (#707). Both are forced to the state the shot shows.
        val detailList = onAllNodes(hasTestTag("detailList"))[0]
        setSeasonOpen(detailList, number = 1, open = false)
        setSeasonOpen(detailList, number = 2, open = true)
        // nav.seasonsTwo just under the floating back button, ticks below it.
        detailList.performScrollToKey("seasonsHeader")
        waitForIdle()
        bringToTop(nav.seasonsTwo, marginPx = 150f, density = device.density)
        capture("detail-seasons")

        tab(nav.progress)
        settle { onAllNodes(hasText(catalog.lighthouse.summary.title)).fetchSemanticsNodes().isNotEmpty() }
        capture("watch-next")

        // A film, watched and rated 8: the Watched filter of the Library, then its card.
        // The Library tab reopens the show's detail it was left on; back out to the list first.
        tab(nav.library)
        settle { onAllNodes(hasContentDescription(nav.back)).fetchSemanticsNodes().isNotEmpty() }
        onAllNodes(hasContentDescription(nav.back))[0].performClick()
        settle { onAllNodes(hasText(nav.watched, substring = true) and hasClickAction()).fetchSemanticsNodes().isNotEmpty() }
        onAllNodes(hasText(nav.watched, substring = true) and hasClickAction())[0].performClick()
        val copperSky = catalog.copperSky.summary.title
        settle { onAllNodes(hasContentDescription(copperSky)).fetchSemanticsNodes().isNotEmpty() }
        onAllNodes(hasClickAction() and (hasContentDescription(copperSky) or hasText(copperSky) or hasAnyDescendantDescribed(copperSky)))[0].performClick()
        settle { onAllNodes(hasTestTag("detailList")).fetchSemanticsNodes().isNotEmpty() }
        capture("movie-detail")

        tab(nav.profile)
        settle { onAllNodes(hasText(nav.stats)).fetchSemanticsNodes().isNotEmpty() }
        // The identity block is the top half; the store shot is the numbers and charts.
        onAllNodes(hasText(nav.stats))[0].performScrollTo()
        bringToTop(nav.stats, marginPx = 60f, density = device.density)
        capture("profile-stats")

        tab(nav.search)
        settle { onAllNodes(hasText(nav.fillLibrary)).fetchSemanticsNodes().isNotEmpty() }
        onAllNodes(hasText(nav.fillLibrary))[0].performClick()
        onAllNodes(hasText(nav.gotIt)).fetchSemanticsNodes().firstOrNull()?.let { onAllNodes(hasText(nav.gotIt))[0].performClick() }
        // The Discover intro, the triage tutorial and the snooze hint each
        // say nav.gotIt, and they can arrive one after another: dismiss until
        // none is left, not just until the card is there (#231).
        // The last match is the topmost root: a dialog over the hint takes
        // the click, the hint under it would not.
        settle {
            val gotIt = onAllNodes(hasText(nav.gotIt))
            gotIt.fetchSemanticsNodes().size.takeIf { it > 0 }?.let { gotIt[it - 1].performClick() }
            onAllNodes(hasTestTag("triage-card")).fetchSemanticsNodes().isNotEmpty() &&
                onAllNodes(hasText(nav.gotIt)).fetchSemanticsNodes().isEmpty()
        }
        capture("triage")

        write(shots, locale, dark, device)
    }

    // Through the click action, not a touch: a touched tab kept its pressed
    // layer in Skiko, and the triage shot showed Profile lit up under a
    // screen that no tab owns. A device shows none (checked on an emulator).
    private fun SkikoComposeUiTest.tab(label: String) {
        onAllNodes(hasText(label) and hasClickAction()).fetchSemanticsNodes().firstOrNull()
            ?.let { onAllNodes(hasText(label) and hasClickAction())[0].performSemanticsAction(SemanticsActions.OnClick) }
            ?: onAllNodes(hasClickAction() and hasAnyDescendantText(label))[0].performSemanticsAction(SemanticsActions.OnClick)
    }

    /**
     * Scrolls until the node with [text] sits [marginPx] below the top edge.
     * Through the scroll action of the tallest scrollable, not a drag: a drag
     * that starts on a row leaves that row's pressed layer in the shot.
     */
    private fun SkikoComposeUiTest.bringToTop(text: String, marginPx: Float, density: Float) {
        waitForIdle()
        val topPx = onAllNodes(hasText(text))[0].getUnclippedBoundsInRoot().top.value * density
        val distance = topPx - marginPx
        if (kotlin.math.abs(distance) < 4f) return
        val scrollables = onAllNodes(hasScrollAction())
        val tallest = scrollables.fetchSemanticsNodes().withIndex().maxBy { it.value.size.height }.index
        scrollables[tallest].performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, distance) }
        waitForIdle()
    }

    /** Waits without advancing the clock (unlike [settle]) until no popup is up. */
    private fun SkikoComposeUiTest.waitForOneRoot() {
        waitUntil(timeoutMillis = 5_000) { onAllNodes(isRoot()).fetchSemanticsNodes().size == 1 }
    }

    /** Opens or closes one season of Detail, scrolling its header into view first (#707). */
    private fun SkikoComposeUiTest.setSeasonOpen(detailList: SemanticsNodeInteraction, number: Int, open: Boolean) {
        detailList.performScrollToKey("season-$number")
        waitForIdle()
        val isOpen = { onAllNodes(hasTestTag("seasonEpisodes$number")).fetchSemanticsNodes().isNotEmpty() }
        if (isOpen() != open) onAllNodes(hasTestTag("seasonHeader$number"))[0].performClick()
        settle { isOpen() == open }
    }

    private fun SkikoComposeUiTest.settle(condition: () -> Boolean) {
        try {
            waitUntil(timeoutMillis = 20_000) { condition() }
        } catch (timeout: androidx.compose.ui.test.ComposeTimeoutException) {
            // What the screen showed instead, to diagnose a step that never settled.
            val debug = File(System.getProperty("java.io.tmpdir"), "muviss-storeshot-timeout.png")
            // With a popup up there is more than one root; the first is the app.
            // Before the first composition there is none, and the timeout is
            // still the error worth reporting.
            val saved = onAllNodes(isRoot()).fetchSemanticsNodes().isNotEmpty()
            if (saved) ImageIO.write(onAllNodes(isRoot())[0].captureToImage().toAwtImage(), "png", debug)
            throw AssertionError("StoreShot step did not settle; ${if (saved) "screen saved to $debug" else "nothing was composed"}", timeout)
        }
        // Let images and the last recomposition land before capturing.
        mainClock.advanceTimeBy(500)
        waitForIdle()
    }

    private fun write(shots: List<Pair<String, java.awt.image.BufferedImage>>, locale: String, dark: Boolean, device: Device) {
        val root = repoRoot()
        if (!dark) {
            val dir = File(root, device.folder(locale)).apply {
                // A shot renamed or dropped since the last render must not linger for deliver/supply to upload.
                if (device.ownsFolder) deleteRecursively() else listFiles()?.filter(device::ownsFile)?.forEach(File::delete)
                mkdirs()
            }
            PLAY_ORDER.forEachIndexed { i, name ->
                shots.firstOrNull { it.first == name }?.let { ImageIO.write(it.second.opaque(), "png", File(dir, device.fileName(i + 1, name))) }
            }
        }
        // The landing's set is the phone's.
        if (locale == "en-US" && device == Device.PHONE) {
            val site = File(root, "website/public/screenshots").apply { mkdirs() }
            val theme = if (dark) "dark" else "light"
            for ((name, image) in shots) if (name in SITE_NAMES) ImageIO.write(image, "png", File(site, "$name-$theme.png"))
        }
    }

    /**
     * The capture without its alpha channel. App Store Connect rejects a screenshot that has one, and
     * Play asks for 24-bit PNGs; the frame is opaque anyway, so only the PNG colour type changes.
     */
    private fun java.awt.image.BufferedImage.opaque(): java.awt.image.BufferedImage {
        val rgb = java.awt.image.BufferedImage(width, height, java.awt.image.BufferedImage.TYPE_INT_RGB)
        rgb.createGraphics().apply {
            drawImage(this@opaque, 0, 0, null)
            dispose()
        }
        return rgb
    }

    /**
     * A render target and where its images go. Play's tablets and the App Store's device classes are
     * portrait; every width here that is past 600dp shows the navigation rail instead of the bottom bar.
     * The App Store sizes are the ones App Store Connect lists for the 6.9", 6.5" and 13" iPad classes
     * (#425); deliver picks the class from the pixel size, the prefix only keeps the files apart.
     */
    private enum class Device(val widthPx: Int, val heightPx: Int, val density: Float, private val folderTemplate: String, private val prefix: String = "") {
        PHONE(1080, 1920, 2.625f, "fastlane/metadata/android/%s/images/phoneScreenshots"),
        SEVEN_INCH(1200, 1920, 2f, "fastlane/metadata/android/%s/images/sevenInchScreenshots"),
        TEN_INCH(1600, 2560, 2f, "fastlane/metadata/android/%s/images/tenInchScreenshots"),
        IPHONE_69(1320, 2868, 3f, "fastlane/screenshots/ios/%s", "iPhone-6.9"),
        IPHONE_65(1284, 2778, 3f, "fastlane/screenshots/ios/%s", "iPhone-6.5"),
        IPAD_13(2064, 2752, 2f, "fastlane/screenshots/ios/%s", "iPad-13"),
        ;

        fun folder(locale: String) = folderTemplate.format(locale)

        /** The App Store folder holds three device classes, so one class must not clear the others'. */
        val ownsFolder: Boolean get() = prefix.isEmpty()

        /** In a shared folder, a file this class wrote: its prefix and the `_` after it, so 6.9 never matches 6.5. */
        fun ownsFile(file: File) = file.name.startsWith("${prefix}_")

        fun fileName(position: Int, name: String) = if (prefix.isEmpty()) "${position}_$name.png" else "${prefix}_${position}_$name.png"

        companion object {
            val EXTRA = listOf(SEVEN_INCH, TEN_INCH, IPHONE_69, IPHONE_65, IPAD_13)
        }
    }

    /** The on-screen text the script finds its way by, per language: the nav labels plus what it waits for or taps. */
    @Suppress("LongParameterList") // A row of a translation table: one field per string, nothing to group.
    private class Copy(
        val search: String,
        val library: String,
        val progress: String,
        val profile: String,
        val fillLibrary: String,
        val watching: String,
        val seasonsTwo: String,
        val stats: String,
        val gotIt: String,
        val watched: String,
        val back: String,
    )

    private companion object {
        const val DAY_MS = 86_400_000L
        val COPY = mapOf(
            "en" to Copy("Search", "Library", "Progress", "Profile", "Fill your library", "Watching", "Seasons (2)", "Stats", "Got it", "Watched", "Back"),
            "es" to Copy("Buscar", "Biblioteca", "Progreso", "Perfil", "Llena tu biblioteca", "Viendo", "Temporadas (2)", "Estadísticas", "Entendido", "Vistas", "Atrás"),
        )
        val PLAY_ORDER = listOf("library", "detail-seasons", "movie-detail", "watch-next", "triage", "profile-stats", "discover")
        val SITE_NAMES = setOf("detail-seasons", "library", "watch-next", "triage", "profile-stats")
    }
}

private fun hasAnyDescendantDescribed(description: String) = androidx.compose.ui.test.hasAnyDescendant(hasContentDescription(description))

private fun hasAnyDescendantText(text: String) = androidx.compose.ui.test.hasAnyDescendant(hasText(text))
