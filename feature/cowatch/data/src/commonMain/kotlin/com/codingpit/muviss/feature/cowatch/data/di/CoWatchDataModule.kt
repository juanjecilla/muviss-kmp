package com.codingpit.muviss.feature.cowatch.data.di
import com.codingpit.muviss.core.network.NotFoundTitles
import com.codingpit.muviss.core.network.WatchProviderFill
import com.codingpit.muviss.core.network.WatchProviderLookup
import com.codingpit.muviss.core.sync.CompanionSync
import com.codingpit.muviss.core.sync.secureRandomHex
import com.codingpit.muviss.feature.collection.api.CollectionApi
import com.codingpit.muviss.feature.collection.api.ListsApi
import com.codingpit.muviss.feature.cowatch.api.CoWatchApi
import com.codingpit.muviss.feature.cowatch.data.CompanionSyncer
import com.codingpit.muviss.feature.cowatch.data.DefaultCoWatchApi
import com.codingpit.muviss.feature.cowatch.data.SqlDelightCoWatchRepository
import com.codingpit.muviss.feature.cowatch.data.SqlDelightWatchProviderCache
import com.codingpit.muviss.feature.cowatch.data.TmdbWatchProviderFill
import com.codingpit.muviss.feature.cowatch.data.TmdbWatchProviderSource
import com.codingpit.muviss.feature.cowatch.domain.AcceptInviteUseCase
import com.codingpit.muviss.feature.cowatch.domain.CoWatchRepository
import com.codingpit.muviss.feature.cowatch.domain.CreateInviteUseCase
import com.codingpit.muviss.feature.cowatch.domain.ObserveActiveCompanionsUseCase
import com.codingpit.muviss.feature.cowatch.domain.ObserveCompanionsUseCase
import com.codingpit.muviss.feature.cowatch.domain.ObserveShortlistUseCase
import com.codingpit.muviss.feature.cowatch.domain.PublishWatchPoolUseCase
import com.codingpit.muviss.feature.cowatch.domain.WatchProviderCache
import com.codingpit.muviss.feature.cowatch.domain.WatchProviderRefresher
import com.codingpit.muviss.feature.cowatch.domain.WatchProviderSource
import org.koin.core.module.Module
import org.koin.dsl.module
/**
 * Co-watch's Koin module (EPIC 41).
 *
 * `CollectionApi` and `ListsApi` are injected as **providers**, not instances,
 * for the reason `WatchNextUseCase` already documents: collection's repository
 * reaches for a peer to derive status, so taking a peer eagerly here closes a
 * construction cycle Koin follows until the stack overflows — on the first
 * frame, before anything renders. `AppGraphTest` is the only test that catches
 * it; `Module.verify()` checks definitions without instantiating and would not.
 */
val coWatchDataModule: Module = module {
    single<CoWatchRepository> { SqlDelightCoWatchRepository(get(), get(), get(), get()) }
    single { CompanionSyncer(get(), get(), get(), get(), get(), get(), get()) }
    // The engine runs the companion cycle after each library cycle, and reads its dirty count for the change trigger (#1437).
    single<CompanionSync> { get<CompanionSyncer>() }
    // #122 (EPIC 41 follow-up): the local cache and the TMDB-backed source
    // behind it, plus the bounded/TTL'd refresher that sits between them and
    // the pool use cases below.
    single { SqlDelightWatchProviderCache(get(), get(), get()) }
    single<WatchProviderCache> { get<SqlDelightWatchProviderCache>() }
    // #740: the same cache, read-only, for Next Pick's "only my services" (no request is ever made through it).
    single<WatchProviderLookup> { get<SqlDelightWatchProviderCache>() }
    // #762: the same source and cache, for Next Pick's bounded fill of titles it has never seen.
    single { NotFoundTitles(get()) }
    single<WatchProviderFill> { TmdbWatchProviderFill(get(), get(), get(), get()) }
    single<WatchProviderSource> { TmdbWatchProviderSource(get(), get(), get()) }
    single { WatchProviderRefresher(get(), get(), get(), erasures = get()) }
    factory { PublishWatchPoolUseCase({ get<CollectionApi>() }, { get<ListsApi>() }, get(), get()) }
    factory { ObserveShortlistUseCase({ get<CollectionApi>() }, { get<ListsApi>() }, get(), get()) }
    factory { ObserveCompanionsUseCase(get()) }
    factory { ObserveActiveCompanionsUseCase(get()) }
    factory { AcceptInviteUseCase(get()) }
    factory { CreateInviteUseCase(get()) { length -> secureRandomHex(length) } }
    single<CoWatchApi> { DefaultCoWatchApi(get(), get(), get(), get(), get(), get()) }
}
