package com.codingpit.muviss.feature.settings.ui.di

import com.codingpit.muviss.feature.settings.domain.ossLicenses
import com.codingpit.muviss.feature.settings.ui.ImportViewModel
import com.codingpit.muviss.feature.settings.ui.LicensesViewModel
import com.codingpit.muviss.feature.settings.ui.MutedGenresViewModel
import com.codingpit.muviss.feature.settings.ui.NextPickSettingsViewModel
import com.codingpit.muviss.feature.settings.ui.PersonalizationViewModel
import com.codingpit.muviss.feature.settings.ui.SettingsViewModel
import com.codingpit.muviss.feature.settings.ui.TasteProfileViewModel
import com.codingpit.muviss.feature.settings.ui.TmdbKeyViewModel
import org.koin.core.module.Module
import org.koin.core.module.dsl.viewModel
import org.koin.core.module.dsl.viewModelOf
import org.koin.dsl.module

val settingsUiModule: Module = module {
    viewModelOf(::SettingsViewModel)
    viewModelOf(::ImportViewModel)
    viewModelOf(::PersonalizationViewModel)
    viewModelOf(::MutedGenresViewModel)
    viewModelOf(::TasteProfileViewModel)
    viewModelOf(::TmdbKeyViewModel)
    viewModelOf(::NextPickSettingsViewModel)
    viewModel { LicensesViewModel(ossLicenses) }
}
