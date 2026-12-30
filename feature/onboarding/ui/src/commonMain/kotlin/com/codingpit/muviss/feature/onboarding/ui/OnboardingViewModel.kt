package com.codingpit.muviss.feature.onboarding.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.codingpit.muviss.core.common.backup.platformCanBackUp
import com.codingpit.muviss.core.common.crash.launchInReporting
import com.codingpit.muviss.core.common.crash.launchReporting
import com.codingpit.muviss.core.common.flags.FeatureFlags
import com.codingpit.muviss.core.common.notifications.SystemNotificationSettings
import com.codingpit.muviss.core.common.notifications.platformCanNotify
import com.codingpit.muviss.core.designsystem.component.TmdbKeyProblem
import com.codingpit.muviss.feature.onboarding.api.OnboardingApi
import com.codingpit.muviss.feature.settings.api.NotificationsChange
import com.codingpit.muviss.feature.settings.api.SaveTmdbKeyResult
import com.codingpit.muviss.feature.settings.api.SettingsApi
import com.codingpit.muviss.feature.settings.api.TasteChoices
import com.codingpit.muviss.feature.settings.api.TasteItem
import com.codingpit.muviss.feature.settings.api.TasteKind
import com.codingpit.muviss.feature.settings.api.TasteProfileApi
import com.codingpit.muviss.feature.settings.api.TmdbDataSource
import com.codingpit.muviss.feature.settings.api.TmdbKeyApi
import com.codingpit.muviss.models.GenreKey
import com.codingpit.muviss.models.MediaType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.joinAll

/** The pages, in order. Three are conditional; see [pagesFor]. */
enum class OnboardingPage { WELCOME, LIBRARY, WATCH_NEXT, DISCOVER, IMPORT, DEVICE_BACKUP, NOTIFICATIONS, TMDB_KEY, MUTED_GENRES, TASTE, DONE }

/**
 * The pages this device shows: the alerts page needs a platform that notifies (not web), the backup page needs a
 * platform whose OS backup Muviss can honour (Device Backup, ADR 0034), and the TMDB key page appears only while
 * the app offers an Own TMDB Key (`byokEnabled`). The Taste page follows the mutes, so a genre already muted is
 * not the next thing offered.
 */
fun pagesFor(canNotify: Boolean, byokOffered: Boolean, canBackUp: Boolean): List<OnboardingPage> = OnboardingPage.entries.filter {
    when (it) {
        OnboardingPage.NOTIFICATIONS -> canNotify
        OnboardingPage.TMDB_KEY -> byokOffered
        OnboardingPage.DEVICE_BACKUP -> canBackUp
        else -> true
    }
}

/**
 * The genres the Muted Genres page offers (ADR 0031): TMDB's TV Talk, News, Reality and Soap. The name
 * is what Settings will list offline; the page's own copy is localized separately.
 */
enum class MutedGenreChoice(val genreId: String, val tmdbName: String) {
    TALK("10767", "Talk"),
    NEWS("10763", "News"),
    REALITY("10764", "Reality"),
    SOAP("10766", "Soap"),
    ;

    val key: GenreKey get() = GenreKey(MediaType.TV, genreId)
}

data class OnboardingUiState(
    /** Empty until the flags that decide it have been read; the screen draws nothing meanwhile. */
    val pages: List<OnboardingPage> = emptyList(),
    val index: Int = 0,
    val notificationsEnabled: Boolean = false,
    /** Device Backup (ADR 0034): what the backup page's switch shows. Off until the person turns it on. */
    val deviceBackupEnabled: Boolean = false,
    /** The user asked for alerts and the OS said no, so the switch snapped back; the page says why. */
    val notificationsDenied: Boolean = false,
    val keySource: TmdbDataSource = TmdbDataSource.MUVISS,
    val keyChecking: Boolean = false,
    val keyProblem: TmdbKeyProblem? = null,
    /** What is muted right now; the page's switches read it. Starts as the shipped default (ADR 0031). */
    val mutedGenres: Set<MutedGenreChoice> = emptySet(),
    /** Poster urls per genre, best-effort: absent offline, and the page shows its text examples alone. */
    val genrePosters: Map<MutedGenreChoice, List<String>> = emptyMap(),
    /** [TasteItem.id]s the person currently likes; the Taste page's chips read it. */
    val likedTaste: Set<String> = emptySet(),
    /**
     * Liked services the device region's list does not offer (#1285): a choice saved under an id another region uses,
     * such as Paramount+ as `531`. The Taste page adds them after the list, so the person can see and unlike them.
     */
    val savedServices: List<TasteItem> = emptyList(),
    /** [TasteItem.id]s whose write is still in flight; their chips are disabled until it lands, so a second tap cannot race it. */
    val tastePending: Set<String> = emptySet(),
    /** The services the Taste page offers first: the device region's curated list (#1298), fixed at construction. */
    val services: List<TasteItem> = emptyList(),
    /** TMDB's full catalogue minus [services], shown behind "More services" (#1286). Empty until asked. */
    val moreServices: List<TasteItem> = emptyList(),
    val moreServicesOpen: Boolean = false,
    /** The last "More services" ask came back empty (offline, or no catalogue): the page says so and the action stays for a retry. */
    val moreServicesUnavailable: Boolean = false,
) {
    val page: OnboardingPage? get() = pages.getOrNull(index)
    val isFirst: Boolean get() = index == 0
    val isLast: Boolean get() = index == pages.lastIndex
}

/**
 * The introduction (EPIC 47). Every page writes what it changes **as it is changed**, through
 * Settings' and the key's own doors, so Skip needs to do nothing but end the flow: it keeps
 * whatever was already set and marks onboarding completed.
 */
@Suppress("LongParameterList") // one Koin dependency per contract the pages write through; the seventh is the Taste Profile (#583)
class OnboardingViewModel(
    private val onboarding: OnboardingApi,
    private val settings: SettingsApi,
    private val tmdbKey: TmdbKeyApi,
    featureFlags: FeatureFlags,
    private val systemNotifications: SystemNotificationSettings,
    private val tasteProfile: TasteProfileApi,
    /** Whether the backup page is offered; the platform's answer in the app, a fixed one in tests. */
    private val canBackUp: Boolean = platformCanBackUp,
) : ViewModel() {

    /** The region the Taste page is for, read once: the device's, or the fallback (#1298). */
    private val serviceRegion: String = settings.deviceServiceRegion()

    private val _state = MutableStateFlow(OnboardingUiState(services = TasteChoices.servicesFor(serviceRegion)))
    val state: StateFlow<OnboardingUiState> = _state.asStateFlow()

    /** What the person has saved, as stored: an unlike removes the saved row, which may be another region's id for the same service. */
    private var savedTaste: List<TasteItem> = emptyList()

    /** TMDB's raw catalogue for the region as last loaded. Kept whole, so [moreServices] is re-derived after every change. */
    private var catalogue: List<TasteItem> = emptyList()

    /**
     * Every write this page starts, so [finish] can wait for them. Leaving cancels the view model's scope,
     * which would otherwise drop a write still in flight. Only touched on the main thread.
     */
    private val pendingWrites = mutableListOf<Job>()

    /** Set once [finish] starts: no new write is accepted after it, so the wait in [finish] is complete. */
    private var finishing = false

    init {
        viewModelScope.launchReporting {
            // Read once: pages appearing or vanishing under a user mid-flow would move their place.
            val byok = featureFlags.byokEnabled.first()
            _state.update { it.copy(pages = pagesFor(platformCanNotify, byok, canBackUp)) }
        }
        settings.observeNotificationsEnabled()
            .onEach { enabled -> _state.update { it.copy(notificationsEnabled = enabled) } }
            .launchInReporting(viewModelScope)
        settings.observeDeviceBackupEnabled()
            .onEach { enabled -> _state.update { it.copy(deviceBackupEnabled = enabled) } }
            .launchInReporting(viewModelScope)
        tmdbKey.observeSource()
            .onEach { source -> _state.update { it.copy(keySource = source) } }
            .launchInReporting(viewModelScope)
        settings.observeMuting()
            .onEach { muting ->
                val muted = MutedGenreChoice.entries.filterTo(linkedSetOf()) { it.key in muting.configured.keys }
                _state.update { it.copy(mutedGenres = muted) }
            }
            .launchInReporting(viewModelScope)
        tasteProfile.observe()
            .onEach { items ->
                savedTaste = items
                // A saved service the device region's list already covers (by id or as the same service, #1297) reads
                // through that chip; only the rest is offered after the list, so a legacy choice stays visible (#1285).
                val saved = items.filter { it.kind == TasteKind.SERVICE && _state.value.services.none { offered -> sameService(it, offered) } }
                _state.update { it.copy(likedTaste = likedIds(items), savedServices = saved).withMoreServices() }
            }
            .launchInReporting(viewModelScope)
        loadGenrePosters()
    }

    /**
     * The "More services" action (#1286): TMDB's live catalogue for the region. The raw catalogue is kept and the
     * list shown is derived from it after every load and every change to what is saved (see [withMoreServices]).
     * An empty answer (offline, or both requests failed) keeps the action on the page, so the person can ask again.
     */
    fun onMoreServices() {
        if (finishing) return
        viewModelScope.launchReporting {
            val loaded = tasteProfile.catalogueServices(serviceRegion)
            if (loaded.isEmpty()) {
                _state.update { it.copy(moreServicesUnavailable = true) }
                return@launchReporting
            }
            catalogue = loaded
            _state.update { it.copy(moreServicesOpen = true, moreServicesUnavailable = false).withMoreServices() }
        }
    }

    /**
     * The catalogue minus what the page already shows (the curated list and the saved services), by the same
     * service (#1297). Re-derived, so a service liked from this list leaves it, and one unliked returns to it.
     */
    private fun OnboardingUiState.withMoreServices(): OnboardingUiState {
        val shown = services + savedServices
        return copy(moreServices = catalogue.filter { candidate -> shown.none { sameService(it, candidate) } })
    }

    /**
     * Likes or unlikes one Taste chip. Written as it is tapped, like every other page. The API refuses a
     * muted genre; the Taste page offers none, so the refusal cannot happen from here. A chip whose write
     * is still in flight ignores further taps (its chip is disabled meanwhile), so writes for one item
     * never race each other.
     */
    fun onTasteToggled(item: TasteItem, liked: Boolean) {
        if (finishing || item.id in _state.value.tastePending) return
        _state.update { it.copy(tastePending = it.tastePending + item.id) }
        write {
            try {
                if (liked) tasteProfile.setLiked(item, true) else savedFor(item).forEach { tasteProfile.setLiked(it, false) }
            } finally {
                _state.update { it.copy(tastePending = it.tastePending - item.id) }
            }
        }
    }

    /**
     * The chips that read as liked. A saved service also likes every region's id for the same service (#1297), so
     * the chip the person sees in their own region is selected when they saved it from another. The stored id
     * itself stays in the set too: a row saved as "02241" keeps its own "SERVICE:02241" chip selected, not only
     * the normalised "SERVICE:2241" that the region ids expand to.
     */
    private fun likedIds(items: List<TasteItem>): Set<String> = items.flatMapTo(linkedSetOf()) { saved ->
        val id = saved.value.toIntOrNull()
        if (saved.kind == TasteKind.SERVICE && id != null) {
            TasteChoices.sameService(id).mapTo(linkedSetOf(saved.id)) { "${TasteKind.SERVICE.name}:$it" }
        } else {
            setOf(saved.id)
        }
    }

    /** The saved rows an unlike of [item] clears: for a service, every saved id that is the same service. */
    private fun savedFor(item: TasteItem): List<TasteItem> = if (item.kind == TasteKind.SERVICE) savedTaste.filter { sameService(it, item) } else listOf(item)

    private fun sameService(a: TasteItem, b: TasteItem): Boolean {
        if (a.kind != TasteKind.SERVICE || b.kind != TasteKind.SERVICE) return false
        val x = a.value.toIntOrNull() ?: return a.value == b.value
        val y = b.value.toIntOrNull() ?: return false
        return y in TasteChoices.sameService(x)
    }

    private fun write(block: suspend CoroutineScope.() -> Unit): Job {
        pendingWrites.removeAll { it.isCompleted }
        return viewModelScope.launchReporting(block).also { pendingWrites += it }
    }

    /**
     * Fetched once, in the background, and never allowed to matter: the page already reads fine from
     * its text examples, so a failure (offline, no key) just leaves the strip out.
     */
    private fun loadGenrePosters() {
        viewModelScope.launchReporting {
            MutedGenreChoice.entries.forEach { choice ->
                val posters = settings.examplesFor(choice.key).mapNotNull { it.posterUrl }
                if (posters.isNotEmpty()) _state.update { it.copy(genrePosters = it.genrePosters + (choice to posters)) }
            }
        }
    }

    fun onGenreMutedToggled(choice: MutedGenreChoice, muted: Boolean) {
        if (finishing) return
        write { settings.setGenreMuted(choice.key, choice.tmdbName, muted) }
    }

    fun next() = _state.update { if (it.isLast) it else it.copy(index = it.index + 1) }

    fun back() = _state.update { if (it.isFirst) it else it.copy(index = it.index - 1) }

    /**
     * Start and Skip alike: whatever the pages wrote stays, and the introduction is done. The first call
     * closes the page to new writes and waits for the ones already accepted: leaving clears this view model
     * and cancels its scope, so a choice still being written would be lost. A second call does nothing.
     */
    fun finish(onFinished: () -> Unit) {
        if (finishing) return
        finishing = true
        val accepted = pendingWrites.toList()
        viewModelScope.launchReporting {
            var completed = false
            try {
                accepted.joinAll()
                onboarding.markCompleted()
                completed = true
            } finally {
                // A failed save reopens the page, so the person can try Start again.
                if (!completed) finishing = false
            }
            onFinished()
        }
    }

    /**
     * The replay bar's Close: the same wait as [finish], but the introduction stays as it was. Leaving a replay
     * pops this page, so a Taste or genre write still in flight has to land first (#1230 review). The page is
     * reopened after leaving: the pop removes whatever is on top, which may be another screen (Import), and this
     * page would otherwise stay on screen refusing every tap.
     */
    fun close(onLeave: () -> Unit) {
        if (finishing) return
        finishing = true
        val accepted = pendingWrites.toList()
        viewModelScope.launchReporting {
            accepted.joinAll()
            onLeave()
            finishing = false
        }
    }

    fun onNotificationsToggled(enabled: Boolean) {
        if (finishing) return
        write {
            val change = settings.setNotificationsEnabled(enabled)
            _state.update { it.copy(notificationsDenied = change == NotificationsChange.DENIED) }
        }
    }

    /** The latest backup write; each toggle waits for the one before it, so they land in order. */
    private var deviceBackupWrite: Job? = null

    /** The backup page's switch (ADR 0034). Nothing is copied now; the OS decides at its next backup. */
    fun onDeviceBackupToggled(enabled: Boolean) {
        if (finishing) return
        val previous = deviceBackupWrite
        deviceBackupWrite = write {
            previous?.join()
            settings.setDeviceBackupEnabled(enabled)
        }
    }

    fun openSystemNotificationSettings() = systemNotifications.open()

    fun saveKey(raw: String, onSaved: () -> Unit) {
        if (finishing || _state.value.keyChecking) return
        _state.update { it.copy(keyChecking = true, keyProblem = null) }
        write {
            // As in Settings' TmdbKeyViewModel: a store failure throws out of save, and the
            // dialog is locked while `keyChecking`, so it is released whatever happens.
            var problem: TmdbKeyProblem? = TmdbKeyProblem.COULD_NOT_CHECK
            var saved = false
            try {
                problem = when (tmdbKey.save(raw)) {
                    SaveTmdbKeyResult.SAVED -> {
                        saved = true
                        null
                    }

                    SaveTmdbKeyResult.MALFORMED -> TmdbKeyProblem.MALFORMED

                    SaveTmdbKeyResult.REJECTED -> TmdbKeyProblem.REJECTED

                    SaveTmdbKeyResult.COULD_NOT_CHECK -> TmdbKeyProblem.COULD_NOT_CHECK

                    // Delete all data cleared the key mid-check: no error, and not "saved" either.
                    SaveTmdbKeyResult.ERASED -> null
                }
            } finally {
                _state.update { it.copy(keyChecking = false, keyProblem = problem) }
            }
            if (saved) onSaved()
        }
    }

    fun useMuvissKey(onDone: () -> Unit) {
        if (finishing) return
        write {
            tmdbKey.clear()
            _state.update { it.copy(keyProblem = null) }
            onDone()
        }
    }

    fun dismissKeyProblem() = _state.update { it.copy(keyProblem = null) }
}
