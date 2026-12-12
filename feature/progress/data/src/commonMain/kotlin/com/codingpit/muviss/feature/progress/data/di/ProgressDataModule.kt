package com.codingpit.muviss.feature.progress.data.di

import com.codingpit.muviss.core.common.flags.FeatureFlags
import com.codingpit.muviss.core.database.MuvissDatabase
import com.codingpit.muviss.feature.progress.api.ProgressApi
import com.codingpit.muviss.feature.progress.data.CollectionTitleStatusSource
import com.codingpit.muviss.feature.progress.data.DefaultProgressApi
import com.codingpit.muviss.feature.progress.data.ProgressPlayObservers
import com.codingpit.muviss.feature.progress.data.RegistryEpisodeCatalogSource
import com.codingpit.muviss.feature.progress.data.SqlDelightEpisodeCatalogStore
import com.codingpit.muviss.feature.progress.data.SqlDelightProgressRepository
import com.codingpit.muviss.feature.progress.domain.AiredCoverage
import com.codingpit.muviss.feature.progress.domain.CatalogAiredCoverage
import com.codingpit.muviss.feature.progress.domain.ClearPlaysUseCase
import com.codingpit.muviss.feature.progress.domain.ClearProgressUseCase
import com.codingpit.muviss.feature.progress.domain.CompletionDetector
import com.codingpit.muviss.feature.progress.domain.EpisodeCatalogCache
import com.codingpit.muviss.feature.progress.domain.EpisodeCatalogSource
import com.codingpit.muviss.feature.progress.domain.EpisodeCatalogStore
import com.codingpit.muviss.feature.progress.domain.FetchEpisodeCatalogUseCase
import com.codingpit.muviss.feature.progress.domain.LibraryTickWrites
import com.codingpit.muviss.feature.progress.domain.MarkAllAiredSeenUseCase
import com.codingpit.muviss.feature.progress.domain.MarkPreviousSeenUseCase
import com.codingpit.muviss.feature.progress.domain.MarkSeasonAiredSeenUseCase
import com.codingpit.muviss.feature.progress.domain.MarkShowAiredSeenUseCase
import com.codingpit.muviss.feature.progress.domain.ObserveEpisodeProgressUseCase
import com.codingpit.muviss.feature.progress.domain.ObserveLastWatchedAtUseCase
import com.codingpit.muviss.feature.progress.domain.ObservePlayCountsUseCase
import com.codingpit.muviss.feature.progress.domain.ObservePlaysUseCase
import com.codingpit.muviss.feature.progress.domain.ObserveRewatchCountsUseCase
import com.codingpit.muviss.feature.progress.domain.ObserveRewatchTimestampsUseCase
import com.codingpit.muviss.feature.progress.domain.ObserveSeenActivityEpochDaysUseCase
import com.codingpit.muviss.feature.progress.domain.ObserveSeenCountUseCase
import com.codingpit.muviss.feature.progress.domain.ObserveSeenEpisodesUseCase
import com.codingpit.muviss.feature.progress.domain.ProgressBulkMutations
import com.codingpit.muviss.feature.progress.domain.ProgressMutations
import com.codingpit.muviss.feature.progress.domain.ProgressPlayMutations
import com.codingpit.muviss.feature.progress.domain.ProgressRepository
import com.codingpit.muviss.feature.progress.domain.ProgressTicks
import com.codingpit.muviss.feature.progress.domain.RecordFirstPlaysUseCase
import com.codingpit.muviss.feature.progress.domain.RecordPlayUseCase
import com.codingpit.muviss.feature.progress.domain.RefreshWatchNextCatalogsUseCase
import com.codingpit.muviss.feature.progress.domain.RemoveLatestPlayUseCase
import com.codingpit.muviss.feature.progress.domain.RemovePlayUseCase
import com.codingpit.muviss.feature.progress.domain.SetMovieWatchedUseCase
import com.codingpit.muviss.feature.progress.domain.TickAddingToLibraryUseCase
import com.codingpit.muviss.feature.progress.domain.TickEpisodeUseCase
import com.codingpit.muviss.feature.progress.domain.TickMovieUseCase
import com.codingpit.muviss.feature.progress.domain.TitleStatusSource
import com.codingpit.muviss.feature.progress.domain.ToggleEpisodeSeenUseCase
import com.codingpit.muviss.feature.progress.domain.UndoBulkMarkUseCase
import com.codingpit.muviss.feature.progress.domain.UnmarkSeasonsUseCase
import com.codingpit.muviss.feature.progress.domain.WatchNextUseCase
import org.koin.core.module.Module
import org.koin.dsl.module

/** Repository + use-case + [ProgressApi] bindings for the progress feature. */
val progressDataModule: Module = module {
    single { get<MuvissDatabase>().episodeProgressQueries }
    single { get<MuvissDatabase>().episodePlayQueries }
    single { get<MuvissDatabase>().episodeQueries }
    single<ProgressRepository> { SqlDelightProgressRepository(get(), get(), get(), get(), get()) }
    single<EpisodeCatalogSource> { RegistryEpisodeCatalogSource(get(), get()) }
    single<EpisodeCatalogStore> { SqlDelightEpisodeCatalogStore(get(), get(), get()) }
    // A single, so every tick shares the one hot Completion flow the shell will collect (#397).
    single<TitleStatusSource> { CollectionTitleStatusSource({ get() }) }
    single { CompletionDetector(get(), get()) }
    single<ProgressApi> { DefaultProgressApi(get(), get(), get(), get(), get(), get(), get(), get()) }

    factory { ObserveEpisodeProgressUseCase(get()) }
    factory { ObserveSeenEpisodesUseCase(get()) }
    factory { ObserveSeenCountUseCase(get()) }
    factory { ObserveSeenActivityEpochDaysUseCase(get()) }
    // What a progress write raises the library snapshot to, from every surface (#1115, #1125, ADR 0037).
    factory<AiredCoverage> { CatalogAiredCoverage(get(), get()) }
    factory { ToggleEpisodeSeenUseCase(get(), get()) }
    factory { TickEpisodeUseCase(get(), get()) }
    factory { TickMovieUseCase(get(), get()) }
    factory { LibraryTickWrites(get(), get(), get(), get(), get()) }
    // `{ get() }`: resolved per call, the same construction cycle as WatchNextUseCase.
    factory { TickAddingToLibraryUseCase(get(), { get() }, get(), get(), get()) }
    factory { ProgressTicks(get(), get(), get(), get(), get(), get()) }
    factory { MarkSeasonAiredSeenUseCase(get(), get()) }
    factory { MarkShowAiredSeenUseCase(get(), get()) }
    factory { UnmarkSeasonsUseCase(get()) }
    factory { UndoBulkMarkUseCase(get()) }
    factory { RecordPlayUseCase(get(), get()) }
    factory { RemoveLatestPlayUseCase(get()) }
    factory { ClearPlaysUseCase(get()) }
    factory { ObservePlayCountsUseCase(get()) }
    factory { ObservePlaysUseCase(get()) }
    factory { ObserveRewatchCountsUseCase(get()) }
    factory { ObserveRewatchTimestampsUseCase(get()) }
    factory { ObserveLastWatchedAtUseCase(get()) }
    factory { ProgressPlayObservers(get(), get(), get(), get()) }
    factory { MarkPreviousSeenUseCase(get(), get(), get()) }
    factory { MarkAllAiredSeenUseCase(get(), get()) }
    factory { ClearProgressUseCase(get()) }
    factory { RecordFirstPlaysUseCase(get(), get()) }
    factory { RemovePlayUseCase(get()) }
    factory { ProgressPlayMutations(get(), get(), get(), get(), get()) }
    factory { ProgressBulkMutations(get(), get(), get(), get(), get(), get()) }
    factory { ProgressMutations(get(), get(), get(), get(), get()) }
    factory { SetMovieWatchedUseCase(get()) }
    factory { FetchEpisodeCatalogUseCase(get()) }
    single { EpisodeCatalogCache(get(), get(), get()) }
    // `{ get() }` rather than `get()`: collection's repository depends on
    // `ProgressApi`, so resolving `CollectionApi` while building it closes a
    // cycle. See WatchNextUseCase's KDoc.
    // The specials setting (#938) is read here, not inside the use case, so a switch reaches Watch Next on the next emission.
    factory { WatchNextUseCase({ get() }, get(), get(), get(), get(), get<FeatureFlags>().countSpecialsTowardProgress) }
    factory { RefreshWatchNextCatalogsUseCase({ get() }, get()) }
}
