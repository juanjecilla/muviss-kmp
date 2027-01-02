package com.codingpit.muviss.di

import com.codingpit.muviss.core.sync.PendingLocalConversion
import com.codingpit.muviss.feature.settings.domain.SettingsRepository
import org.koin.core.module.Module
import org.koin.dsl.module

/**
 * Joins `:core:sync` to the settings feature's legacy Muted Genres conversion (ADR 0036, #644). The same shape as
 * [accountDeletionBridgeModule]: `:core:sync` declares [PendingLocalConversion] as a bare seam, and settings
 * converts its own legacy string without knowing sync exists.
 *
 * It goes through the settings repository, not a second store, so the conversion sync runs and the one the
 * Settings flow runs share one lock and cannot interleave.
 *
 * Must come after `syncModule` in [appModules]: that module binds the no-op default, and Koin's last binding wins.
 */
val mutedGenresSyncBridgeModule: Module = module {
    // Resolved per call, as the account deletion bridge is: SyncEngine takes this seam when it is built, and
    // an eager get() of the settings graph here could close a construction cycle through it (#279).
    single<PendingLocalConversion> {
        PendingLocalConversion { get<SettingsRepository>().convertLegacyMutedGenres() }
    }
}
