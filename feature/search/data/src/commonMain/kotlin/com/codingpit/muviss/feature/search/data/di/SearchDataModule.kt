package com.codingpit.muviss.feature.search.data.di

import com.codingpit.muviss.core.database.MuvissDatabase
import com.codingpit.muviss.feature.search.data.AppSettingsSearchOnboarding
import com.codingpit.muviss.feature.search.data.HttpLineupRepository
import com.codingpit.muviss.feature.search.data.SqlDelightDiscoverCache
import com.codingpit.muviss.feature.search.data.TmdbSearchRepository
import com.codingpit.muviss.feature.search.domain.ChipSearchUseCase
import com.codingpit.muviss.feature.search.domain.DiscoverCache
import com.codingpit.muviss.feature.search.domain.DiscoverFeed
import com.codingpit.muviss.feature.search.domain.DiscoverMediaUseCase
import com.codingpit.muviss.feature.search.domain.DiscoverShelves
import com.codingpit.muviss.feature.search.domain.EpisodeDetailUseCase
import com.codingpit.muviss.feature.search.domain.GenresUseCase
import com.codingpit.muviss.feature.search.domain.LineupRepository
import com.codingpit.muviss.feature.search.domain.LoadGalleryUseCase
import com.codingpit.muviss.feature.search.domain.MediaDetailUseCase
import com.codingpit.muviss.feature.search.domain.MoreLikeThisUseCase
import com.codingpit.muviss.feature.search.domain.PersonDetailUseCase
import com.codingpit.muviss.feature.search.domain.RecommendationsUseCase
import com.codingpit.muviss.feature.search.domain.SearchEntitiesUseCase
import com.codingpit.muviss.feature.search.domain.SearchMediaUseCase
import com.codingpit.muviss.feature.search.domain.SearchOnboarding
import com.codingpit.muviss.feature.search.domain.SearchRepository
import com.codingpit.muviss.feature.search.domain.SimilarMediaUseCase
import com.codingpit.muviss.feature.search.domain.TrendingUseCase
import com.codingpit.muviss.feature.search.domain.WatchProvidersUseCase
import org.koin.core.module.Module
import org.koin.dsl.module

/** Repository + use-case bindings for the search feature. */
val searchDataModule: Module = module {
    single<SearchRepository> { TmdbSearchRepository(get(), get(), get()) }
    single<SearchOnboarding> { AppSettingsSearchOnboarding(get(), get()) }
    factory { SearchMediaUseCase(get()) }
    factory { SearchEntitiesUseCase(get()) }
    factory { ChipSearchUseCase(get()) }
    factory { TrendingUseCase(get()) }
    factory { MediaDetailUseCase(get()) }
    factory { EpisodeDetailUseCase(get()) }
    factory { LoadGalleryUseCase(get()) }
    factory { PersonDetailUseCase(get()) }
    factory { DiscoverMediaUseCase(get()) }
    factory { GenresUseCase(get()) }
    factory { WatchProvidersUseCase(get()) }
    factory { RecommendationsUseCase(get()) }
    factory { SimilarMediaUseCase(get()) }
    factory { MoreLikeThisUseCase(get(), get()) }
    // Discover's offline cache (#724): raw TMDB answers, per device, read before the network.
    single { get<MuvissDatabase>().discoverCacheQueries }
    // "For you"'s copy (#785) lives in the same cache, in its own table.
    single { get<MuvissDatabase>().forYouCacheQueries }
    single<DiscoverCache> { SqlDelightDiscoverCache(get(), get(), get(), get()) }
    factory { DiscoverFeed(get(), get(), get(), get()) }
    // The Lineup (EPIC 54): one instance, so two callers cannot fetch it at once.
    single { get<MuvissDatabase>().lineupCacheQueries }
    single<LineupRepository> { HttpLineupRepository(get(), get(), get(), get(), get(), get(), get()) }
    single { DiscoverShelves(get(), get(), get(), get(), get()) }
}
