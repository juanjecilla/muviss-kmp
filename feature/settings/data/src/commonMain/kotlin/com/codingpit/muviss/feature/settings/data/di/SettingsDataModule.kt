package com.codingpit.muviss.feature.settings.data.di

import com.codingpit.muviss.core.common.flags.FeatureFlags
import com.codingpit.muviss.core.common.review.ReviewLedger
import com.codingpit.muviss.core.database.MuvissDatabase
import com.codingpit.muviss.core.database.NewRowRegionSource
import com.codingpit.muviss.core.network.MetadataLocale
import com.codingpit.muviss.core.network.MutableMetadataLocale
import com.codingpit.muviss.feature.nextpick.api.NextPickPreferences
import com.codingpit.muviss.feature.settings.api.SettingsApi
import com.codingpit.muviss.feature.settings.api.TasteProfileApi
import com.codingpit.muviss.feature.settings.api.TmdbKeyApi
import com.codingpit.muviss.feature.settings.data.AppSettingsFeatureFlags
import com.codingpit.muviss.feature.settings.data.AppSettingsNextPickPreferences
import com.codingpit.muviss.feature.settings.data.DefaultSettingsApi
import com.codingpit.muviss.feature.settings.data.DefaultTasteProfileApi
import com.codingpit.muviss.feature.settings.data.DeviceBackupWrites
import com.codingpit.muviss.feature.settings.data.ExportQueries
import com.codingpit.muviss.feature.settings.data.GitHubLatestRelease
import com.codingpit.muviss.feature.settings.data.MutedGenresSession
import com.codingpit.muviss.feature.settings.data.NewRowRegion
import com.codingpit.muviss.feature.settings.data.OwnTmdbKeySettings
import com.codingpit.muviss.feature.settings.data.RegistryImportMediaDetailsSource
import com.codingpit.muviss.feature.settings.data.SettingsLocaleSync
import com.codingpit.muviss.feature.settings.data.SqlDelightBackupRestorer
import com.codingpit.muviss.feature.settings.data.SqlDelightLocalDataEraser
import com.codingpit.muviss.feature.settings.data.SqlDelightReviewLedger
import com.codingpit.muviss.feature.settings.data.SqlDelightSettingsRepository
import com.codingpit.muviss.feature.settings.data.SqlDelightTasteProfileRepository
import com.codingpit.muviss.feature.settings.data.SqlDelightUpdateNoticeStore
import com.codingpit.muviss.feature.settings.data.TmdbExternalIdResolver
import com.codingpit.muviss.feature.settings.data.TmdbGenreCatalog
import com.codingpit.muviss.feature.settings.data.TmdbWatchProviderCatalog
import com.codingpit.muviss.feature.settings.domain.ApplyImportUseCase
import com.codingpit.muviss.feature.settings.domain.BackupRestorer
import com.codingpit.muviss.feature.settings.domain.CheckForUpdatesUseCase
import com.codingpit.muviss.feature.settings.domain.ClearTmdbKeyUseCase
import com.codingpit.muviss.feature.settings.domain.DeleteAllDataUseCase
import com.codingpit.muviss.feature.settings.domain.ExportDataUseCase
import com.codingpit.muviss.feature.settings.domain.ExternalIdResolver
import com.codingpit.muviss.feature.settings.domain.GenericCsvImportParser
import com.codingpit.muviss.feature.settings.domain.GenreCatalog
import com.codingpit.muviss.feature.settings.domain.ImportActions
import com.codingpit.muviss.feature.settings.domain.ImportMediaDetailsSource
import com.codingpit.muviss.feature.settings.domain.ImportParser
import com.codingpit.muviss.feature.settings.domain.LatestReleaseSource
import com.codingpit.muviss.feature.settings.domain.LoadGenresUseCase
import com.codingpit.muviss.feature.settings.domain.LoadServiceCatalogUseCase
import com.codingpit.muviss.feature.settings.domain.LocalDataEraser
import com.codingpit.muviss.feature.settings.domain.MutedGenresActions
import com.codingpit.muviss.feature.settings.domain.ObserveFeedbackLinksUseCase
import com.codingpit.muviss.feature.settings.domain.ObserveSettingsUseCase
import com.codingpit.muviss.feature.settings.domain.ObserveTasteProfileUseCase
import com.codingpit.muviss.feature.settings.domain.ObserveTmdbDataSourceUseCase
import com.codingpit.muviss.feature.settings.domain.ObserveUpdateNoticeUseCase
import com.codingpit.muviss.feature.settings.domain.PreviewImportUseCase
import com.codingpit.muviss.feature.settings.domain.SaveTmdbKeyUseCase
import com.codingpit.muviss.feature.settings.domain.SetCrashReportsEnabledUseCase
import com.codingpit.muviss.feature.settings.domain.SetDeviceBackupEnabledUseCase
import com.codingpit.muviss.feature.settings.domain.SetLanguageUseCase
import com.codingpit.muviss.feature.settings.domain.SetNotificationsEnabledUseCase
import com.codingpit.muviss.feature.settings.domain.SetRegionUseCase
import com.codingpit.muviss.feature.settings.domain.SetTasteItemUseCase
import com.codingpit.muviss.feature.settings.domain.SetThemeUseCase
import com.codingpit.muviss.feature.settings.domain.SetUpdateCheckEnabledUseCase
import com.codingpit.muviss.feature.settings.domain.SettingsActions
import com.codingpit.muviss.feature.settings.domain.SettingsObservations
import com.codingpit.muviss.feature.settings.domain.SettingsRepository
import com.codingpit.muviss.feature.settings.domain.TasteProfileRepository
import com.codingpit.muviss.feature.settings.domain.TraktImportParser
import com.codingpit.muviss.feature.settings.domain.TvTimeImportParser
import com.codingpit.muviss.feature.settings.domain.UpdateNoticeStore
import com.codingpit.muviss.feature.settings.domain.WatchProviderCatalog
import com.codingpit.muviss.models.GenreKey
import io.ktor.client.HttpClient
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import org.koin.core.module.Module
import org.koin.core.module.dsl.createdAtStart
import org.koin.core.module.dsl.withOptions
import org.koin.dsl.bind
import org.koin.dsl.module

/**
 * Repository + use-case + [SettingsApi] bindings for the settings feature.
 * Also binds `:core:network`'s [MetadataLocale] (see that interface's doc)
 * to a live [MutableMetadataLocale], and starts [SettingsLocaleSync] eagerly
 * so it stays in sync from app startup.
 *
 * EPIC 18 (import) bindings: the three [ImportParser]s are constructed
 * directly (they're stateless, no need for Koin to manage them individually)
 * and handed to [PreviewImportUseCase] as a list; [TmdbExternalIdResolver]
 * and [RegistryImportMediaDetailsSource] are this feature's own network-
 * touching seams (see their KDoc for why they aren't collection/progress's).
 */
val settingsDataModule: Module = module {
    single { get<MuvissDatabase>().appSettingsQueries }
    single<SettingsRepository> {
        // Resolved now, not inside the lambda: a collector still running after Koin closed would call it and throw.
        val newRowRegion = get<NewRowRegionSource>()
        SqlDelightSettingsRepository(
            get(),
            ExportQueries(get<MuvissDatabase>()),
            get(),
            get(),
            get(),
            get<MuvissDatabase>(),
            get(),
            { newRowRegion.region() },
        )
    }
    single { DeviceBackupWrites(get()) }
    // The desktop update notice (#82, ADR 0041). Built everywhere, but only the desktop screen ever asks it anything.
    single<UpdateNoticeStore> { SqlDelightUpdateNoticeStore(get(), get(), get(), get()) }
    // Its own client, derived from the shared one and never added to it (ADR 0041): GitHub's status is read by the caller.
    single<LatestReleaseSource> { GitHubLatestRelease(get<HttpClient>().config { expectSuccess = false }) }
    // The store-review counters (#410): per device, the same appSettings row as the switches above.
    single<ReviewLedger> { SqlDelightReviewLedger(get(), get()) }
    single { MutedGenresSession() }
    single<GenreCatalog> { TmdbGenreCatalog(get(), get()) }
    factory { LoadGenresUseCase(get()) }
    single<WatchProviderCatalog> { TmdbWatchProviderCatalog(get(), get()) }
    factory { LoadServiceCatalogUseCase(get()) }
    single<SettingsApi> { DefaultSettingsApi(get(), get(), get(), get(), get()) }
    single<BackupRestorer> { SqlDelightBackupRestorer(get(), get(), get()) }
    single<NewRowRegionSource> { NewRowRegion(get()) }
    single<LocalDataEraser> {
        // Resolved now, not inside the lambda: a collector still running after Koin closed would call it and throw.
        val newRowRegion = get<NewRowRegionSource>()
        SqlDelightLocalDataEraser(get(), get(), get(), get(), get(), get(), get(), get(), get(), get(), get(), newRowRegion = { newRowRegion.region() })
    }
    single<TmdbKeyApi> { OwnTmdbKeySettings(get()) }
    single<TasteProfileRepository> { SqlDelightTasteProfileRepository(get<MuvissDatabase>().tasteProfileQueries, get(), get()) }
    factory { ObserveTasteProfileUseCase(get(), mutedGenreKeys(get())) }
    factory { SetTasteItemUseCase(get(), mutedGenreKeys(get())) }
    single<TasteProfileApi> { DefaultTasteProfileApi(get(), get(), get()) }
    factory { DeleteAllDataUseCase(get()) }
    single<FeatureFlags> { AppSettingsFeatureFlags(get(), get(), get(), get(), get(), get()) }
    single<NextPickPreferences> { AppSettingsNextPickPreferences(get(), get(), get()) }

    single { MutableMetadataLocale() } bind MetadataLocale::class
    single { SettingsLocaleSync(get(), get(), get(), get()) } withOptions { createdAtStart() }

    factory { ObserveSettingsUseCase(get()) }
    factory { ObserveFeedbackLinksUseCase(get(), get(), get()) }
    factory { SettingsObservations(get(), get()) }
    factory { SetThemeUseCase(get()) }
    factory { SetLanguageUseCase(get()) }
    factory { SetRegionUseCase(get()) }
    factory { SetNotificationsEnabledUseCase(get(), get()) }
    factory { SetCrashReportsEnabledUseCase(get()) }
    factory { SetDeviceBackupEnabledUseCase(get()) }
    factory { ObserveUpdateNoticeUseCase(get(), get()) }
    factory { SetUpdateCheckEnabledUseCase(get()) }
    factory { CheckForUpdatesUseCase(get(), get(), get()) }
    factory { MutedGenresActions(get()) }
    factory { ExportDataUseCase(get(), get()) }
    factory { ObserveTmdbDataSourceUseCase(get()) }
    factory { SaveTmdbKeyUseCase(get()) }
    factory { ClearTmdbKeyUseCase(get()) }
    factory { SettingsActions(get(), get(), get(), get(), get(), get(), get(), get()) }

    single<ExternalIdResolver> { TmdbExternalIdResolver(get(), get()) }
    single<ImportMediaDetailsSource> { RegistryImportMediaDetailsSource(get(), get()) }
    factory { listOf<ImportParser>(TraktImportParser(), TvTimeImportParser(), GenericCsvImportParser()) }
    factory { PreviewImportUseCase(get(), get()) }
    factory { ApplyImportUseCase(get(), get(), get()) }
    factory { ImportActions(get(), get(), get()) }
}

private fun mutedGenreKeys(settings: SettingsRepository): Flow<Set<GenreKey>> = settings.observeSettings().map { it.mutedGenres.mapTo(linkedSetOf()) { entry -> entry.key } }
