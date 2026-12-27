package com.codingpit.muviss.core.common.flags

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged

/**
 * Which drag scheme the triage deck uses (ADR 0010).
 *
 * [FOUR_WAY] maps all four verdicts onto directions (left = Skip, right =
 * Later, up = Caught up, down = Watching). [THREE_WAY] keeps the first three
 * and leaves Watching to its button, trading reach for fewer mis-hits on the
 * least discoverable direction. Both ship; neither is a temporary experiment
 * arm, because nothing in this app measures which one wins — see
 * [AnalyticsTracker][com.codingpit.muviss.core.common.analytics.AnalyticsTracker].
 */
enum class TriageControlScheme {
    FOUR_WAY,
    THREE_WAY,
    ;

    companion object {
        val DEFAULT: TriageControlScheme = FOUR_WAY

        /** Tolerates anything unrecognised in storage — a flag must never crash the app. */
        fun fromStored(raw: String?): TriageControlScheme = entries.firstOrNull { it.name == raw } ?: DEFAULT
    }
}

/**
 * How long a Snooze waits before the deck raises the title again (EPIC 42,
 * ADR 0023).
 *
 * [ASK_EACH_TIME] is not a duration. It means the app asks on every snooze
 * instead of applying a stored one, and it is the only route to a freely
 * chosen date — the presets exist so the common case costs one press.
 */
enum class SnoozePeriod {
    ONE_WEEK,
    ONE_MONTH,
    THREE_MONTHS,
    ASK_EACH_TIME,
    ;

    /** Days to add to today. Null for [ASK_EACH_TIME], which has no duration of its own. */
    val days: Long?
        get() = when (this) {
            ONE_WEEK -> 7L
            ONE_MONTH -> 30L
            THREE_MONTHS -> 90L
            ASK_EACH_TIME -> null
        }

    companion object {
        val DEFAULT: SnoozePeriod = ONE_WEEK

        /** Tolerates anything unrecognised in storage — a flag must never crash the app. */
        fun fromStored(raw: String?): SnoozePeriod = entries.firstOrNull { it.name == raw } ?: DEFAULT
    }
}

/**
 * Where a Snooze that has come due re-enters the deck (EPIC 42, ADR 0023).
 *
 * [MIXED_IN] caps how many due titles any one batch may carry, so a long
 * absence drains over several batches instead of burying discovery — the
 * "tidied-up library resurfacing card by card" failure ADR 0010 exists to
 * prevent. [FIRST] and [LAST] are for people who would rather clear them in
 * one go, or never be interrupted by them.
 */
enum class SnoozePlacement {
    MIXED_IN,
    FIRST,
    LAST,
    ;

    companion object {
        val DEFAULT: SnoozePlacement = MIXED_IN

        /** Tolerates anything unrecognised in storage — a flag must never crash the app. */
        fun fromStored(raw: String?): SnoozePlacement = entries.firstOrNull { it.name == raw } ?: DEFAULT
    }
}

/**
 * Seam for runtime feature flags.
 *
 * The only implementation reads the local `appSettings` row, so almost every
 * flag is a per-device preference the user sets in Settings. [byokEnabled] is
 * the exception: it is served by
 * [RemoteConfig][com.codingpit.muviss.core.common.remoteconfig.RemoteConfig]
 * and is read-only here. It is declared as
 * an interface here — rather than being folded into `SettingsApi` — so that a
 * remote configuration source can be bound in its place later without any
 * caller changing, exactly as `MetadataProvider` (ADR 0001) and `SyncBackend`
 * (ADR 0009) abstract their vendors.
 */
interface FeatureFlags {
    val triageControlScheme: Flow<TriageControlScheme>

    /**
     * The app-wide motion switch. Off means every animation the app plays on
     * purpose should be skipped, not shortened — a transition either happens or
     * the end state appears immediately.
     *
     * Direct manipulation is not an animation and is out of scope: a card
     * tracking a finger keeps tracking it with this off, because that motion
     * *is* the gesture rather than a decoration on top of it.
     */
    val animationsEnabled: Flow<Boolean>

    /**
     * The triage deck's own card animations — the committed card's fly-out, the
     * undo re-entry, and the stack promoting behind it.
     *
     * Narrows [animationsEnabled] rather than competing with it: readers take
     * the AND of the two, so the master switch turns this off regardless. It
     * exists because the deck is the one screen that throws a card clear across
     * the display, and someone can want that gone without flattening the rest
     * of the app.
     */
    val triageDeckAnimations: Flow<Boolean>

    /**
     * The feedback a tick plays — the row highlight and slide on Progress, the
     * row flash and season pulse on Detail, and the milestone burst (EPIC 52).
     *
     * Narrows [animationsEnabled] like [triageDeckAnimations] does: readers
     * take the AND of the two, which is [tickAnimationsActive]. The haptic is
     * not governed by either; it is direct feedback, not an animation. Per
     * device and never synced.
     */
    val tickAnimations: Flow<Boolean>

    /**
     * Whether this device may sync without being asked (EPIC 40, ADR 0021).
     * Off by default. Per device and never synced: it is a statement about
     * *this* device's battery and data plan, not about the library.
     *
     * Only one of three layers: the build must ship background sync
     * (`SyncAvailability.isBackgroundAvailable`) and there must be a session and
     * an entitlement. `SyncEngine` enforces all of them, so reading this flag
     * elsewhere is for presentation, never for permission.
     */
    val syncAutomatically: Flow<Boolean>

    /**
     * How long a Snooze waits before the deck raises the title again. A
     * per-device preference and never synced: the Snoozes themselves are user
     * data and cross devices, but how patient *this* device is does not.
     */
    val triageSnoozePeriod: Flow<SnoozePeriod>

    /** Where a due Snooze re-enters the deck. Per device, like the period. */
    val triageSnoozePlacement: Flow<SnoozePlacement>

    /**
     * Whether finishing a title (a Completion, EPIC 51) offers "What's next?" (#403). On by default. Per device and never
     * synced: whether this device interrupts the person after a finish is not a fact about the library. The once-a-day
     * cap belongs to the prompt itself (#400), not to this switch.
     */
    val completionPromptEnabled: Flow<Boolean>

    /**
     * Whether season 0 (Specials) counts toward a title's progress (#938, ADR 0037). Off by default. Per device and never
     * synced: it changes how this device reads a title's progress, not what the library holds. Read at read time only, so
     * the snapshot never carries specials and a switch takes effect on the next read.
     */
    val countSpecialsTowardProgress: Flow<Boolean>

    /**
     * Whether a title whose only unseen aired episodes are specials keeps its Watch Next row in the app and both widgets
     * (#842). On by default, which is what that row has always done. Never synced: it decides what this device shows,
     * not what the library holds. Android Device Backup restores it with the database, like every appSettings value.
     * Read at render time, so the filtering stays in one place per surface.
     */
    val showSpecialsLeft: Flow<Boolean>

    /**
     * Whether the assistant's Watch Next list (AppFunctions, #1459) includes those same titles. Off by default, which is
     * what the list has always done: an entry with no next episode reads as caught up to an agent. Never synced. Android's
     * backup agent turns it off on a phone restored from Device Backup (#1977), and the assistant treats it as off until
     * the app has confirmed it on that install (#2011).
     */
    val specialsLeftInAssistant: Flow<Boolean>

    /**
     * Whether the app *offers* to take an Own TMDB Key (EPIC 46). Served by
     * Remote Config, so there is no setter, and it governs the entry UI only: a
     * stored key keeps being used when this turns off (ADR 0027).
     */
    val byokEnabled: Flow<Boolean>

    suspend fun setTriageControlScheme(scheme: TriageControlScheme)

    suspend fun setAnimationsEnabled(enabled: Boolean)

    suspend fun setTriageDeckAnimations(enabled: Boolean)

    suspend fun setTickAnimations(enabled: Boolean)

    suspend fun setSyncAutomatically(enabled: Boolean)

    suspend fun setTriageSnoozePeriod(period: SnoozePeriod)

    suspend fun setTriageSnoozePlacement(placement: SnoozePlacement)

    suspend fun setCompletionPromptEnabled(enabled: Boolean)

    suspend fun setCountSpecialsTowardProgress(enabled: Boolean)

    suspend fun setShowSpecialsLeft(enabled: Boolean)

    suspend fun setSpecialsLeftInAssistant(enabled: Boolean)
}

/** [FeatureFlags.tickAnimations] narrowed by the master [FeatureFlags.animationsEnabled]: the value readers act on. */
val FeatureFlags.tickAnimationsActive: Flow<Boolean>
    get() = combine(animationsEnabled, tickAnimations) { app, tick -> app && tick }.distinctUntilChanged()
