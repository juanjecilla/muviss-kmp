package com.codingpit.muviss

import com.codingpit.muviss.feature.settings.data.SettingsLocaleSync
import org.koin.mp.KoinPlatformTools

/**
 * Waits for the stored metadata language and region to apply. A run that asks TMDB as soon as Koin starts calls it
 * first (desktop's scheduled check, ADR 0042; the Android and iOS background refreshes; the Android widget): it would
 * otherwise refresh titles in the default language.
 */
suspend fun awaitMetadataLocale() {
    KoinPlatformTools.defaultContext().get().get<SettingsLocaleSync>().awaitApplied()
}
