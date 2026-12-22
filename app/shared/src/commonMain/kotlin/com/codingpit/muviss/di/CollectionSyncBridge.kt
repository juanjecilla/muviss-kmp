package com.codingpit.muviss.di

import com.codingpit.muviss.core.sync.TitleRefresher
import com.codingpit.muviss.feature.collection.api.CollectionApi
import com.codingpit.muviss.feature.settings.data.SettingsLocaleSync
import com.codingpit.muviss.models.MediaId
import org.koin.core.module.Module
import org.koin.dsl.module

/**
 * Joins `:core:sync` to the collection feature — the same shape as
 * [billingSyncBridgeModule], and for the same reason (ADR 0018/0004):
 * `:core:sync` declares [TitleRefresher] as a bare seam so it never learns
 * what `CollectionApi` is, and the collection feature publishes one without
 * knowing sync exists. See `TitleRefresher`'s KDoc and issue #101.
 *
 * Must come after both `syncModule` and `collectionDataModule` in
 * [appModules]: `syncModule` binds [TitleRefresher]'s permissive default, and
 * Koin's last binding wins.
 *
 * It waits for the stored metadata language first (#1762): a sync can be what starts the process (the Android hourly
 * worker, a coordinator run), and its pull would otherwise refetch the titles in the default language.
 */
val collectionSyncBridgeModule: Module = module {
    single<TitleRefresher> {
        val collection = get<CollectionApi>()
        val localeSync = get<SettingsLocaleSync>()
        TitleRefresher { mediaIds ->
            localeSync.awaitApplied()
            collection.refreshTitles(mediaIds.map(MediaId::parse).toSet())
        }
    }
}
