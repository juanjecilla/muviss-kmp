package com.codingpit.muviss

import com.codingpit.muviss.feature.settings.data.SettingsLocaleSync
import org.koin.mp.KoinPlatformTools

/**
 * Waits for the stored metadata language and region to apply. Desktop's scheduled check calls it after Koin starts
 * (ADR 0042): it asks TMDB at once, and would otherwise refresh titles in the default language.
 */
suspend fun awaitMetadataLocale() {
    KoinPlatformTools.defaultContext().get().get<SettingsLocaleSync>().awaitApplied()
}
