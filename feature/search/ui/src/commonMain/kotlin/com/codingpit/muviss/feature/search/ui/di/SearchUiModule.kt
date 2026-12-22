package com.codingpit.muviss.feature.search.ui.di

import com.codingpit.muviss.core.common.flags.FeatureFlags
import com.codingpit.muviss.core.common.flags.tickAnimationsActive
import com.codingpit.muviss.feature.search.domain.ShelfSource
import com.codingpit.muviss.feature.search.ui.AddToListViewModel
import com.codingpit.muviss.feature.search.ui.ChipSearchViewModel
import com.codingpit.muviss.feature.search.ui.DetailPeers
import com.codingpit.muviss.feature.search.ui.DetailViewModel
import com.codingpit.muviss.feature.search.ui.DiscoverIntroViewModel
import com.codingpit.muviss.feature.search.ui.EpisodeDetailViewModel
import com.codingpit.muviss.feature.search.ui.ImageViewerArgs
import com.codingpit.muviss.feature.search.ui.ImageViewerViewModel
import com.codingpit.muviss.feature.search.ui.NamedTitlesViewModel
import com.codingpit.muviss.feature.search.ui.NotificationNudgeViewModel
import com.codingpit.muviss.feature.search.ui.PersonViewModel
import com.codingpit.muviss.feature.search.ui.SearchViewModel
import com.codingpit.muviss.feature.search.ui.ShelfViewModel
import com.codingpit.muviss.feature.search.ui.ShelvesViewModel
import com.codingpit.muviss.feature.settings.api.TasteProfileApi
import com.codingpit.muviss.models.EpisodeId
import com.codingpit.muviss.models.MediaId
import com.codingpit.muviss.models.PersonId
import org.koin.core.module.Module
import org.koin.core.module.dsl.viewModel
import org.koin.core.module.dsl.viewModelOf
import org.koin.dsl.module

val searchUiModule: Module = module {
    // The motion switch is a flow, which the constructor-reflecting DSL cannot supply on its own.
    viewModel { SearchViewModel(get(), get(), get(), get(), get(), get(), get(), get(), get<FeatureFlags>().animationsEnabled, get<TasteProfileApi>().observe()) }
    viewModelOf(::DiscoverIntroViewModel)
    viewModelOf(::ShelvesViewModel)
    viewModel { (shelfId: String) -> ShelfViewModel(shelfId, get(), get()) }
    viewModel { (source: ShelfSource, name: String) -> NamedTitlesViewModel(source, name, get()) }
    viewModel { ChipSearchViewModel(get(), get(), get(), get(), get<TasteProfileApi>().observe(), get()) }
    viewModel { (id: MediaId) -> DetailViewModel(id, get(), DetailPeers(get(), get(), get(), get()), get(), get(), get(), get(), get<FeatureFlags>().tickAnimationsActive, get<FeatureFlags>().countSpecialsTowardProgress) }
    viewModel { (id: MediaId) -> AddToListViewModel(id, get()) }
    viewModel { (id: MediaId) -> NotificationNudgeViewModel(id, get(), get()) }
    viewModel { (id: EpisodeId) -> EpisodeDetailViewModel(id, get(), get(), get(), get(), get()) }
    viewModel { (args: ImageViewerArgs) -> ImageViewerViewModel(args.mediaId, args.episodeId, args.kind, args.seed, get()) }
    viewModel { (id: PersonId) -> PersonViewModel(id, get(), get(), get()) }
}
