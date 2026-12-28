package com.codingpit.muviss.core.sync

/**
 * The first-run value of each Display Preference, as a fresh `appSettings` row holds it (ADR 0036).
 *
 * These values are not the merge rule. `RemoteApplier.planDisplayPreferencesPush` keeps a local member only when
 * its stored mark (`changedMembers`, see `DisplayPreferenceMembers`) is set, and every unmarked member takes the
 * account's value, even when that differs from these. Only one code path reads these constants: the theme an
 * unrecognised pulled value falls back to (`RemoteApplier`'s `toGroup`). The marks are derived in `AppSettings.sq`,
 * which repeats these literals in SQL, for a dirty group with no stored mask and for owner adoption or "resync
 * everything". `DisplayPreferenceDefaultsTest` pins these against the row `ensureRow` creates. It does not check
 * the column defaults in `AppSettings.sq`, so a change to a column default is not caught there.
 */
internal object DisplayPreferenceDefaults {
    const val THEME = "SYSTEM"
    const val LANGUAGE = ""
    const val REGION = "US"
    const val ANIMATIONS_ENABLED = true
    const val TRIAGE_DECK_ANIMATIONS = true
    const val TICK_ANIMATIONS = true
    const val TRIAGE_CONTROL_SCHEME = "FOUR_WAY"
    const val TRIAGE_SNOOZE_PERIOD = "ONE_WEEK"
    const val TRIAGE_SNOOZE_PLACEMENT = "MIXED_IN"
    const val MUTED_GENRES_IN_SEARCH = false

    /** The values `AppTheme` has (feature:settings:domain, which sync cannot see). Pinned by DisplayPreferencesSyncTest. */
    val THEMES: Set<String> = setOf("LIGHT", "DARK", "SYSTEM")
}

/**
 * One bit per Display Preference, the marks `AppSettings.sq` keeps for the members this device changed since the
 * account last saw its group (`selectDisplayPreferencesDirtyMembers`, #801). Mirrors the literals there;
 * `DisplayPreferenceMembersTest` pins each setter to its bit.
 */
internal object DisplayPreferenceMembers {
    const val THEME = 1L
    const val LANGUAGE = 2L
    const val REGION = 4L
    const val ANIMATIONS_ENABLED = 8L
    const val TRIAGE_DECK_ANIMATIONS = 16L
    const val TICK_ANIMATIONS = 32L
    const val TRIAGE_CONTROL_SCHEME = 64L
    const val TRIAGE_SNOOZE_PERIOD = 128L
    const val TRIAGE_SNOOZE_PLACEMENT = 256L
    const val MUTED_GENRES_IN_SEARCH = 512L
}

/** The ten Display Preferences as one value, the shape the group's rows and `appSettings` share. */
internal data class DisplayPreferencesGroup(
    val theme: String,
    val language: String,
    val region: String,
    val animationsEnabled: Boolean,
    val triageDeckAnimations: Boolean,
    val tickAnimations: Boolean,
    val triageControlScheme: String,
    val triageSnoozePeriod: String,
    val triageSnoozePlacement: String,
    val mutedGenresInSearch: Boolean,
)
