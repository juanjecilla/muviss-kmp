package com.codingpit.muviss

import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.NavigationRailItemDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.adaptive.currentWindowAdaptiveInfo
import androidx.compose.material3.adaptive.navigationsuite.NavigationSuiteDefaults
import androidx.compose.material3.adaptive.navigationsuite.NavigationSuiteScaffold
import androidx.compose.material3.adaptive.navigationsuite.NavigationSuiteType
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavController
import androidx.navigation.NavDestination.Companion.hasRoute
import androidx.navigation.NavDestination.Companion.hierarchy
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.window.core.layout.WindowSizeClass
import coil3.SingletonImageLoader
import com.codingpit.muviss.app.shared.generated.resources.Res
import com.codingpit.muviss.app.shared.generated.resources.persistence_not_persisted
import com.codingpit.muviss.app.shared.generated.resources.persistence_read_only_tab
import com.codingpit.muviss.app.shared.generated.resources.persistence_reload_to_save
import com.codingpit.muviss.app.shared.generated.resources.persistence_stale
import com.codingpit.muviss.app.shared.generated.resources.persistence_write_failed
import com.codingpit.muviss.core.common.AppDispatchers
import com.codingpit.muviss.core.common.crash.CrashReporter
import com.codingpit.muviss.core.common.notifications.SystemNotificationSettings
import com.codingpit.muviss.core.common.remoteconfig.RemoteConfig
import com.codingpit.muviss.core.database.DatabaseDriverFactory
import com.codingpit.muviss.core.database.PersistenceState
import com.codingpit.muviss.core.database.PersistenceStatus
import com.codingpit.muviss.core.designsystem.component.LocalOpenTmdbKeySettings
import com.codingpit.muviss.core.designsystem.component.PersistenceBanner
import com.codingpit.muviss.core.designsystem.layout.LocalNavigationBarBottomInset
import com.codingpit.muviss.core.designsystem.layout.ScreenInsets
import com.codingpit.muviss.core.designsystem.layout.navigationBarBottomHeight
import com.codingpit.muviss.core.designsystem.text.UiText
import com.codingpit.muviss.core.designsystem.theme.MuvissTheme
import com.codingpit.muviss.core.network.MetadataLocale
import com.codingpit.muviss.core.sync.CoWatchSwitch
import com.codingpit.muviss.core.sync.SignInFeedback
import com.codingpit.muviss.core.sync.SyncAvailability
import com.codingpit.muviss.core.sync.SyncBackend
import com.codingpit.muviss.core.sync.SyncCoordinator
import com.codingpit.muviss.core.sync.SyncEngine
import com.codingpit.muviss.di.appModules
import com.codingpit.muviss.di.rememberDatabaseDriverFactory
import com.codingpit.muviss.feature.collection.ui.collectionSection
import com.codingpit.muviss.feature.cowatch.ui.CompanionsRoute
import com.codingpit.muviss.feature.cowatch.ui.ShortlistRoute
import com.codingpit.muviss.feature.cowatch.ui.coWatchSection
import com.codingpit.muviss.feature.nextpick.ui.CompletionPromptViewModel
import com.codingpit.muviss.feature.nextpick.ui.CompletionSheetHost
import com.codingpit.muviss.feature.nextpick.ui.NextPickRoute
import com.codingpit.muviss.feature.nextpick.ui.nextPickSection
import com.codingpit.muviss.feature.onboarding.api.OnboardingApi
import com.codingpit.muviss.feature.onboarding.data.ApplySystemMotionDefault
import com.codingpit.muviss.feature.onboarding.ui.OnboardingRoute
import com.codingpit.muviss.feature.onboarding.ui.onboardingSection
import com.codingpit.muviss.feature.profile.ui.profileSection
import com.codingpit.muviss.feature.progress.ui.progressSection
import com.codingpit.muviss.feature.search.ui.DetailRoute
import com.codingpit.muviss.feature.search.ui.ImageViewerRoute
import com.codingpit.muviss.feature.search.ui.SearchRoute
import com.codingpit.muviss.feature.search.ui.searchSection
import com.codingpit.muviss.feature.settings.api.SettingsApi
import com.codingpit.muviss.feature.settings.api.ThemeMode
import com.codingpit.muviss.feature.settings.ui.ImportRoute
import com.codingpit.muviss.feature.settings.ui.LocalSystemNotificationSettings
import com.codingpit.muviss.feature.settings.ui.SettingsRoute
import com.codingpit.muviss.feature.settings.ui.settingsSection
import com.codingpit.muviss.feature.triage.api.TriageDeckSeeds
import com.codingpit.muviss.feature.triage.ui.SeededDeckRoute
import com.codingpit.muviss.feature.triage.ui.TriageRoute
import com.codingpit.muviss.feature.triage.ui.triageSection
import com.codingpit.muviss.review.ReviewPromptOnCompletion
import com.codingpit.muviss.sync.PlatformSyncTriggers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.koin.compose.KoinApplication
import org.koin.compose.koinInject
import org.koin.compose.viewmodel.koinViewModel
import org.koin.core.module.Module
import org.koin.dsl.module

/**
 * Leaves a replayed introduction by popping it, but only while it is the top entry. Import can be opened over it
 * while a Taste or genre write is still saving; popping then would also remove Import and cancel an apply still
 * running there. In that case the introduction stays, and the page takes its taps again once the leave returns.
 */
internal fun NavController.leaveReplayedIntroduction() {
    if (currentDestination?.hasRoute(OnboardingRoute::class) == true) {
        popBackStack<OnboardingRoute>(inclusive = true)
    }
}

/**
 * Root entry point for every platform. Starts Koin (or, on Android, reuses
 * the instance `MuvissApplication` already started at process start so the
 * EPIC 5 background worker can reach it too — see [org.koin.compose.KoinApplication],
 * which no-ops its own `startKoin` when a global instance already exists)
 * and hosts the app.
 *
 * [deepLinkMediaId] carries the media id from an Android notification tap
 * (`DetailRoute`'s string form); once consumed the caller clears it via
 * [onDeepLinkConsumed] so backgrounding/foregrounding the app doesn't
 * re-navigate. Both default to no-op for platforms with no such deep link.
 *
 * [openNextPick] is the `muviss://next-pick` link (the widget's empty state, EPIC 51): it opens the Pick
 * Session over the start screen, cleared through [onOpenNextPickConsumed] like [deepLinkMediaId].
 *
 * [oauthCode] is the same idea for sign-in (ADR 0014): the authorization code
 * from a `muviss://auth-callback` redirect, cleared through
 * [onOAuthCodeConsumed] once redeemed. It is handled here rather than in the
 * profile screen because the redirect can arrive long after that screen —
 * and its ViewModel — is gone.
 *
 * [controller] defaults to one created here, which is what every platform but
 * desktop wants. Desktop passes its own, created in the `Window` scope, so the
 * `MenuBar` there and the `NavHost` here drive the same navigation — see
 * [MuvissAppController].
 */
@Suppress("DEPRECATION") // KoinApplication(config=) overload not present in this Koin version.
@Composable
fun MuvissApp(
    deepLinkMediaId: String? = null,
    onDeepLinkConsumed: () -> Unit = {},
    openNextPick: Boolean = false,
    onOpenNextPickConsumed: () -> Unit = {},
    oauthCode: String? = null,
    onOAuthCodeConsumed: () -> Unit = {},
    controller: MuvissAppController = rememberMuvissAppController(),
) {
    // Called directly rather than in `remember {}` (RememberReturnType: those return Unit). Both run before the
    // first composition below uses Koin or Coil, and both are idempotent, so a recomposition repeats them harmlessly.
    MuvissCrashReporting.ensureStarted()
    configureImageLoader()
    val databaseDriverFactory = rememberDatabaseDriverFactory()
    KoinApplication(application = { modules(appModules + platformDatabaseModule(databaseDriverFactory)) }) {
        // Idempotent (`following`), so on Android/iOS/desktop this is a harmless
        // second call — their own startup (`MuvissApplication.onCreate`,
        // `IosAppStartup.start`, desktop's `main`) already made the first one.
        // Web has no such pre-Koin hook (`Main.kt` just composes `MuvissApp()`),
        // so this is the *only* place it happens there, and it has to be here
        // rather than next to `ensureStarted()` above: `followSettings()`
        // resolves `SettingsApi` off the running Koin instance, which does not
        // exist yet at that point in this function — only inside this content
        // lambda, once `KoinApplication` above has started it.
        MuvissCrashReporting.followSettings()
        val settingsApi = koinInject<SettingsApi>()
        val themeMode by settingsApi.observeThemeMode().collectAsStateWithLifecycle(initialValue = ThemeMode.SYSTEM)
        val darkTheme = when (themeMode) {
            ThemeMode.LIGHT -> false
            ThemeMode.DARK -> true
            ThemeMode.SYSTEM -> isSystemInDarkTheme()
        }
        AutoSyncOnForeground()
        AskForReviewAfterCompletion()
        RefreshRemoteConfigOnForeground()
        CompleteOAuthOnRedirect(oauthCode, onOAuthCodeConsumed)
        MuvissTheme(darkTheme = darkTheme) {
            CompositionLocalProvider(
                LocalSystemNotificationSettings provides koinInject<SystemNotificationSettings>(),
                // "TMDB rejected your key" offers a way to Settings, where the key lives (#321).
                LocalOpenTmdbKeySettings provides { controller.destinations.firstOrNull { it.route == SettingsRoute }?.let(controller::navigateTo) },
                // Read here, where the window reports the navigation bar; modal sheets are their own windows (#1219 review).
                LocalNavigationBarBottomInset provides navigationBarBottomHeight(),
            ) {
                val startRoute = rememberStartRoute(hasDeepLink = deepLinkMediaId != null || openNextPick)
                if (startRoute == null) {
                    // The decision is one local read; drawing nothing meanwhile beats flashing
                    // the Search tab (and the trending request it makes) before the introduction.
                    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background))
                } else {
                    MuvissScaffold(controller, startRoute, deepLinkMediaId, onDeepLinkConsumed, openNextPick, onOpenNextPickConsumed)
                }
            }
        }
    }
}

/**
 * Best-effort sync whenever the app comes to the foreground (EPIC 9, gated by
 * EPIC 40). Lives here rather than in the profile feature because it must fire
 * no matter which screen is visible — `ProfileViewModel`'s lifetime is scoped
 * to the Profile screen's own back-stack entry, this is scoped to the whole
 * app.
 *
 * It asks [SyncCoordinator], which asks [SyncEngine] with
 * `SyncTrigger.Foreground`, and the *engine* decides: with the automatic-sync
 * switch off (the default) this does nothing at all. It used to call
 * `syncNow()` unconditionally, i.e. it was the one place sync ran without the
 * user having asked (ADR 0021). `ON_START` and `ON_RESUME` both fire on a
 * return; the coordinator's 60 s window collapses them. Also starts the
 * coordinator, which watches for local writes while the switch is on.
 */
@Composable
private fun AutoSyncOnForeground() {
    val coordinator = koinInject<SyncCoordinator>()
    LaunchedEffect(coordinator) { coordinator.start() }
    PlatformSyncTriggers(coordinator)
    LifecycleEventEffect(Lifecycle.Event.ON_START) { coordinator.onForeground() }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { coordinator.onForeground() }
}

/**
 * Starts the store-review listener (#410) for as long as the app is composed. It is started here,
 * rather than from a screen, for the same reason as [AutoSyncOnForeground]: a Completion can be
 * made on any tab. Nothing in this composable decides anything; the policy lives in
 * [ReviewPromptOnCompletion] and the use case under it.
 */
@Composable
private fun AskForReviewAfterCompletion() {
    val listener = koinInject<ReviewPromptOnCompletion>()
    LaunchedEffect(listener) { listener.start(this) }
}

/**
 * Asks Remote Config for a fresh copy whenever the app comes to the foreground
 * (EPIC 45, ADR 0026). [RemoteConfig.refreshIfStale] decides whether an hour has
 * passed, so `ON_START` on every return costs nothing in the common case, and a
 * defaults-only build makes no request at all.
 *
 * Off the main thread and launched, never awaited: a slow CDN must not delay the
 * first frame or any screen. Background paths (the WorkManager and BGTask
 * workers, the desktop timer) never go through here, so they read whatever was
 * stored at the last foreground.
 */
@Composable
private fun RefreshRemoteConfigOnForeground() {
    val remoteConfig = koinInject<RemoteConfig>()
    val io = koinInject<AppDispatchers>().io
    val scope = rememberCoroutineScope()
    LifecycleEventEffect(Lifecycle.Event.ON_START) {
        scope.launch(io) { remoteConfig.refreshIfStale() }
    }
}

/**
 * Redeems an OAuth authorization code for a session (ADR 0014).
 *
 * At app scope for the same reason as [AutoSyncOnForeground], only more so:
 * the browser round-trip can outlive the profile screen entirely, and on a
 * cold start the redirect *is* the launch, so there is no ViewModel around to
 * receive it. Nothing is returned to a caller — `SyncBackend.session` is a
 * Flow, so a successful exchange reaches the profile screen on its own.
 *
 * A failure is reported through [SignInFeedback] rather than dropped. It used
 * to be dropped, on the reasoning that staying signed out was itself the
 * correct state and the recovery — which was true and still useless: sign-in
 * shipped broken, and a failure that looks identical to "not attempted" hid it
 * through three rounds of diagnosis.
 *
 * On success this calls `syncEngine.syncNow()` — a `Manual` trigger — even
 * with the automatic-sync switch off. That is a decision, not a gap: see ADR
 * 0021, "Sign-in still syncs once, with the switch off" (issue #115).
 */
@Composable
private fun CompleteOAuthOnRedirect(authCode: String?, onConsumed: () -> Unit) {
    val backend = koinInject<SyncBackend>()
    val syncEngine = koinInject<SyncEngine>()
    val feedback = koinInject<SignInFeedback>()
    // The exchange deliberately runs in the composition's scope rather than the
    // effect's own. Consuming the code clears the state this effect is keyed
    // on, and a LaunchedEffect is cancelled the moment its key changes — so
    // doing the work inside it would abort at the first suspension point,
    // which is the exchange itself. Sign-in then failed silently every time.
    // rememberCoroutineScope outlives a key change; it ends when the composable
    // leaves composition.
    val scope = rememberCoroutineScope()
    LaunchedEffect(authCode) {
        val code = authCode ?: return@LaunchedEffect
        // Still consumed immediately: the code is single-use server-side, and
        // re-delivering the same intent must not redeem it twice.
        onConsumed()
        scope.launch {
            backend.completeOAuth(code)
                .onSuccess { syncEngine.syncNow() }
                // Reported rather than swallowed: this is the only place that
                // knows why sign-in failed, and the profile screen is the only
                // place that can say so. Fixed copy, not `it.message` — the
                // exchange can fail with a Ktor/Supabase exception whose text
                // embeds the request URL, same reason `TmdbProvider` never
                // shows a raw exception either (see EPIC 27, CLAUDE.md).
                .onFailure { feedback.report() }
        }
    }
}

/**
 * Where this session starts, or null until it is known (EPIC 47).
 *
 * A fresh install starts on the introduction; an upgraded install and everyone after the first
 * run start on Search. **A launch that arrives with a deep link starts on Search too** — a widget
 * or a notification tap lands where the user tapped, and the introduction stays pending for the
 * next plain launch rather than being marked done: they may not have seen it yet.
 *
 * Decided once, from the first value: the flag flips to completed the moment the introduction
 * finishes, and a start destination that followed it would rebuild the graph under the user.
 */
@Composable
private fun rememberStartRoute(hasDeepLink: Boolean): Any? {
    val onboarding = koinInject<OnboardingApi>()
    val completed by produceState<Boolean?>(initialValue = null) { value = onboarding.observeCompleted().first() }
    val route = remember(completed) { startRouteFor(completed, hasDeepLink = hasDeepLink) }
    // A fresh install takes its animations default from the OS's reduce-motion setting, once, on its first
    // launch whatever the start route; the use case keeps its own mark, so a choice made in Settings
    // afterwards is never touched (#394).
    val applyMotionDefault = koinInject<ApplySystemMotionDefault>()
    LaunchedEffect(Unit) { applyMotionDefault() }
    return route
}

/** The decision [rememberStartRoute] makes, apart from the reading: null while [completed] is unknown. */
internal fun startRouteFor(completed: Boolean?, hasDeepLink: Boolean): Any? = when {
    completed == null -> null
    completed || hasDeepLink -> SearchRoute
    else -> OnboardingRoute()
}

/**
 * Binds the platform-built [DatabaseDriverFactory] instance into the Koin
 * graph. It has to be created in composition (Android needs a `Context`), so
 * it cannot live in the common [appModules] list alongside `databaseModule`.
 */
private fun platformDatabaseModule(driverFactory: DatabaseDriverFactory): Module = module {
    single { driverFactory }
}

/**
 * The way into co-watch, or null when this build has no sync to build it on or co-watch is switched off
 * remotely (#1158). Feature screens render their co-watch link only for a non-null callback.
 */
internal fun coWatchEntry(availability: SyncAvailability, switchedOn: Boolean, open: () -> Unit): (() -> Unit)? = if (availability.isConfigured() && switchedOn) open else null

/**
 * Leaves co-watch when it is switched off remotely (#1245). [coWatchEntry] only removes the way *into* co-watch, so a
 * Companions or Shortlist screen already open would keep its actions: invite, accept and pool edits. Popping the
 * screens, not just the link to them, is what makes the switch mean something for the screen the person is on.
 *
 * Unknown (null, before the stored copy is read) leaves the stack alone, so a restored co-watch screen is not
 * dropped on a cold start before the switch has a value.
 *
 * The effect is also keyed on the top back-stack entry: a tab switch that restores a saved stack (`navigateTo`
 * saves and restores each tab's stack) can bring a Companions or Shortlist entry back on top while the switch stays
 * off, and that restore changes no [enabled] value. Re-checking on every navigation pops it again. The check is a
 * no-op when no co-watch entry is on the active stack, so the extra keys cost nothing.
 */
@Composable
internal fun CoWatchSwitchGuard(enabled: Boolean?, navController: NavController) {
    val topEntry by navController.currentBackStackEntryAsState()
    LaunchedEffect(enabled, topEntry) {
        if (enabled == false) {
            navController.popBackStack<ShortlistRoute>(inclusive = true)
            navController.popBackStack<CompanionsRoute>(inclusive = true)
        }
    }
}

@Composable
private fun MuvissScaffold(
    controller: MuvissAppController,
    startRoute: Any,
    deepLinkMediaId: String? = null,
    onDeepLinkConsumed: () -> Unit = {},
    openNextPick: Boolean = false,
    onOpenNextPickConsumed: () -> Unit = {},
) {
    val navController = controller.navController
    val backStackEntry by navController.currentBackStackEntryAsState()
    val currentDestination = backStackEntry?.destination

    // Co-watch is built on sync, so a build without sync (ADR 0018), or one where
    // co-watch is switched off remotely (#1158), shows no way into it. The routes
    // stay registered; nothing links to them.
    val syncAvailability = koinInject<SyncAvailability>()
    val coWatchSwitch = koinInject<CoWatchSwitch>()
    val coWatchOn by coWatchSwitch.enabled.collectAsState(initial = false)
    // Null until the stored copy is read (#1245): only a known "off" leaves a co-watch screen.
    val coWatchKnown by coWatchSwitch.enabled.collectAsState<Boolean, Boolean?>(initial = null)
    CoWatchSwitchGuard(enabled = coWatchKnown, navController = navController)
    // Next Pick's Deck result hands its titles to Triage through this seam before it opens the seeded deck (#554).
    val triageSeeds = koinInject<TriageDeckSeeds>()
    // The TMDB content language. Read at composition, so a Detail or Person link opens in the language its screen shows (#996).
    val metadataLocale = koinInject<MetadataLocale>()
    val openCoWatch = remember(syncAvailability, coWatchOn, navController) {
        coWatchEntry(syncAvailability, coWatchOn) { navController.navigate(CompanionsRoute) }
    }

    // The one place that observes the back stack, so the one place that can
    // tell a platform host which destination is showing. Desktop's MenuBar is
    // composed in the Window's own composition and has no other way to know.
    LaunchedEffect(currentDestination) {
        controller.currentDestination =
            controller.destinations.firstOrNull { dest ->
                currentDestination?.hierarchy?.any { it.hasRoute(dest.route::class) } == true
            }
        controller.showingOnboarding = currentDestination?.hasRoute(OnboardingRoute::class) == true
    }

    // The screen a crash report was on (#907): a navigation breadcrumb with the route's class name only. The listener
    // is removed with the composition, so a rebuilt NavController is never left feeding a stale one.
    DisposableEffect(navController) {
        val listener = NavController.OnDestinationChangedListener { _, destination, _ ->
            CrashReporter.recordNavigation(destination.route)
        }
        navController.addOnDestinationChangedListener(listener)
        onDispose { navController.removeOnDestinationChangedListener(listener) }
    }

    LaunchedEffect(deepLinkMediaId) {
        if (deepLinkMediaId != null) {
            navController.navigate(DetailRoute(deepLinkMediaId))
            onDeepLinkConsumed()
        }
    }

    // The widget's empty state (muviss://next-pick). Opened over whatever the start route was, the way the
    // Library's entry opens it, so back returns to where the launch landed.
    LaunchedEffect(openNextPick) {
        if (openNextPick) {
            controller.openNextPick()
            onOpenNextPickConsumed()
        }
    }

    val accountChangePending = rememberAccountChangePending()

    // Window-size-class-driven navigation: bottom bar on compact (<600dp),
    // nav rail on medium and expanded — a rail keeps posters full-width and
    // five destinations never warrant a drawer (design doc §06).
    val windowSizeClass = currentWindowAdaptiveInfo().windowSizeClass
    val showingOnboarding = currentDestination?.hasRoute(OnboardingRoute::class) == true
    val layoutType = when {
        // The introduction is full-screen: nothing in the bar is reachable until it ends.
        showingOnboarding -> NavigationSuiteType.None

        // So is the Image Viewer: artwork edge to edge, nothing but its own controls on top.
        currentDestination?.hasRoute(ImageViewerRoute::class) == true -> NavigationSuiteType.None

        windowSizeClass.isWidthAtLeastBreakpoint(WindowSizeClass.WIDTH_DP_MEDIUM_LOWER_BOUND) -> NavigationSuiteType.NavigationRail

        else -> NavigationSuiteType.NavigationBar
    }

    // Amber pill indicator + amber selected label, per the design mockups.
    // Built here because the navigationSuiteItems DSL is not composable.
    val itemColors = NavigationSuiteDefaults.itemColors(
        navigationBarItemColors = NavigationBarItemDefaults.colors(
            selectedIconColor = MaterialTheme.colorScheme.onPrimaryContainer,
            selectedTextColor = MaterialTheme.colorScheme.primary,
            indicatorColor = MaterialTheme.colorScheme.primaryContainer,
        ),
        navigationRailItemColors = NavigationRailItemDefaults.colors(
            selectedIconColor = MaterialTheme.colorScheme.onPrimaryContainer,
            selectedTextColor = MaterialTheme.colorScheme.primary,
            indicatorColor = MaterialTheme.colorScheme.primaryContainer,
        ),
    )

    NavigationSuiteScaffold(
        layoutType = layoutType,
        navigationSuiteColors = NavigationSuiteDefaults.colors(
            navigationBarContainerColor = MaterialTheme.colorScheme.surfaceContainer,
            navigationRailContainerColor = MaterialTheme.colorScheme.surfaceContainer,
        ),
        navigationSuiteItems = {
            controller.destinations.forEach { dest ->
                val selected =
                    currentDestination?.hierarchy?.any {
                        it.hasRoute(dest.route::class)
                    } == true
                item(
                    selected = selected,
                    onClick = { controller.navigateTo(dest) },
                    icon = { NavItemIcon(dest, needsAttention = accountChangePending && dest.key == ACCOUNT_CHANGE_DESTINATION_KEY) },
                    // At 200 % text the five labels no longer fit their slots and break mid-word
                    // ("Searc/h"). The bar's labels stop scaling at 1.3×; the rest of the app does not.
                    label = { CappedFontScale(NAV_LABEL_MAX_FONT_SCALE) { Text(dest.label, maxLines = 1) } },
                    colors = itemColors,
                )
            }
        },
    ) {
        // The nav bar and rail inset themselves, but NavigationSuiteScaffold
        // hands its content no padding and takes no contentWindowInsets — so
        // without this every screen not built on an M3 Scaffold draws its first
        // pixel under the status bar and camera cutout. One wrap fixes all of
        // them, on every platform.
        // Every route keeps this top padding, immersive ones included (they extend up into it themselves), so no
        // navigation state moves a screen. See ScreenInsets.
        ScreenInsets {
            Column {
                val persistence = koinInject<PersistenceStatus>()
                val warning = rememberPersistenceWarning(persistence)
                PersistenceBanner(
                    message = warning?.message,
                    actionLabel = warning?.actionLabel,
                    onAction = persistence::reloadPage,
                )
                // The "What's next?" sheet (EPIC 51, #400) is hosted here rather than on a screen: its
                // trigger is a hot flow, so it must be collecting when a tick finishes a title.
                CompletionSheetHost(
                    viewModel = koinViewModel<CompletionPromptViewModel>(),
                    onWhatsNext = { anchor -> navController.navigate(NextPickRoute(anchor?.toString())) },
                )
                NavHost(
                    navController = navController,
                    startDestination = startRoute,
                    // M3 fade-through: outgoing fades and settles to 0.92, incoming
                    // fades in from 1.02 — every destination inherits it from here.
                    enterTransition = {
                        fadeIn(tween(durationMillis = 210, delayMillis = 90)) +
                            scaleIn(initialScale = 1.02f, animationSpec = tween(durationMillis = 210, delayMillis = 90))
                    },
                    exitTransition = {
                        fadeOut(tween(durationMillis = 90)) +
                            scaleOut(targetScale = 0.92f, animationSpec = tween(durationMillis = 90))
                    },
                    popEnterTransition = {
                        fadeIn(tween(durationMillis = 210, delayMillis = 90)) +
                            scaleIn(initialScale = 0.92f, animationSpec = tween(durationMillis = 210, delayMillis = 90))
                    },
                    popExitTransition = {
                        fadeOut(tween(durationMillis = 90)) +
                            scaleOut(targetScale = 1.02f, animationSpec = tween(durationMillis = 90))
                    },
                ) {
                    searchSection(
                        navController,
                        onOpenTriage = { navController.navigate(TriageRoute) },
                        onOpenNextPick = controller::openNextPickFrom,
                        linkLanguage = { metadataLocale.language },
                        refreshRequests = controller.refreshRequests,
                    )
                    collectionSection(
                        navController,
                        onOpenDetail = { id -> navController.navigate(DetailRoute(id.toString())) },
                        onOpenSearch = { controller.destinations.firstOrNull { it.key == "search" }?.let(controller::navigateTo) },
                        onOpenNextPick = controller::openNextPick,
                    )
                    progressSection(
                        onOpenDetail = { id -> navController.navigate(DetailRoute(id.toString())) },
                        onOpenCoWatch = openCoWatch,
                        onOpenNextPick = controller::openNextPick,
                    )
                    profileSection(navController, onOpenCompanions = openCoWatch)
                    settingsSection(
                        navController,
                        onOpenTriage = { navController.navigate(TriageRoute) },
                        onReplayIntroduction = { navController.navigate(OnboardingRoute(replay = true)) },
                    )
                    onboardingSection(
                        onFinished = { replay ->
                            if (replay) {
                                navController.popBackStack()
                            } else {
                                navController.navigate(SearchRoute) { popUpTo<OnboardingRoute> { inclusive = true } }
                            }
                        },
                        // Import belongs to Settings' :ui, a peer (ADR 0004), so the shell makes the hop;
                        // finishing it pops back here with the page the user was on.
                        onOpenImport = { navController.navigate(ImportRoute) },
                        // A replay from Settings leaves by popping back to it. Pop the introduction itself: Import may be on top (#1230).
                        onLeave = { navController.leaveReplayedIntroduction() },
                    )
                    // Not a top-level destination — reached from Discover and Settings.
                    triageSection(navController, onOpenDetail = { id -> navController.navigate(DetailRoute(id.toString())) })
                    coWatchSection(navController, onOpenDetail = { id -> navController.navigate(DetailRoute(id.toString())) })
                    // Not a bottom-bar destination: reached from the completion sheet and the entry points (EPIC 51).
                    nextPickSection(
                        navController,
                        onOpenDeck = { cards ->
                            triageSeeds.seed(cards)
                            navController.navigate(SeededDeckRoute)
                        },
                    )
                }
            }
        }
    }
}

/**
 * The sentence that describes this session's storage, and the way out of it when
 * there is one, or null when there is nothing to say.
 *
 * Null for [PersistenceState.Durable] and for [PersistenceState.Pending] —
 * Pending specifically, so the tab that *is* the writer never flashes a warning
 * in the milliseconds before the lock election answers. Every platform but web
 * is permanently Durable, so the banner is drawn on exactly the platform that
 * has the problem without any of the screens knowing which one that is.
 *
 * Only a tab that is not saving because another tab has the lock, or because its
 * copy is out of date (#62), offers a reload. A reload fixes an out-of-date copy
 * outright; behind another tab's lock it only returns this tab to read-only until
 * that tab is closed, so the label does not promise saving. It is not offered
 * where no lock exists at all, or on a failed write, since a reload changes neither.
 */
@Composable
private fun rememberPersistenceWarning(status: PersistenceStatus): PersistenceWarning? {
    val state by status.state.collectAsStateWithLifecycle()
    val reload = UiText.Resource(Res.string.persistence_reload_to_save)
    return when (state) {
        PersistenceState.Pending, PersistenceState.Durable -> null
        PersistenceState.ReadOnlyTab -> PersistenceWarning(UiText.Resource(Res.string.persistence_read_only_tab), reload)
        PersistenceState.Stale -> PersistenceWarning(UiText.Resource(Res.string.persistence_stale), reload)
        PersistenceState.NotPersisted -> PersistenceWarning(UiText.Resource(Res.string.persistence_not_persisted), null)
        PersistenceState.WriteFailed -> PersistenceWarning(UiText.Resource(Res.string.persistence_write_failed), null)
    }
}

private class PersistenceWarning(val message: UiText, val actionLabel: UiText?)

private fun configureImageLoader() {
    SingletonImageLoader.setSafe { context -> createImageLoader(context) }
}

/** Largest font scale the bottom-bar labels follow. Beyond it the labels would overflow their slots. */
private const val NAV_LABEL_MAX_FONT_SCALE = 1.3f

/** Content whose text stops growing at [max] times the base size: the user's setting still applies up to there. */
@Composable
private fun CappedFontScale(max: Float, content: @Composable () -> Unit) {
    val density = LocalDensity.current
    CompositionLocalProvider(LocalDensity provides Density(density.density, minOf(density.fontScale, max)), content = content)
}
