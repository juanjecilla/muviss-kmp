package com.codingpit.muviss.di

import com.codingpit.muviss.core.billing.di.billingModule
import com.codingpit.muviss.core.common.di.commonModule
import com.codingpit.muviss.core.database.di.databaseModule
import com.codingpit.muviss.core.network.di.networkModule
import com.codingpit.muviss.core.remoteconfig.di.remoteConfigModule
import com.codingpit.muviss.core.secrets.di.secretsModule
import com.codingpit.muviss.core.sync.di.syncModule
import com.codingpit.muviss.feature.collection.data.di.collectionDataModule
import com.codingpit.muviss.feature.collection.ui.di.collectionUiModule
import com.codingpit.muviss.feature.cowatch.data.di.coWatchDataModule
import com.codingpit.muviss.feature.cowatch.ui.di.coWatchUiModule
import com.codingpit.muviss.feature.nextpick.data.di.nextPickDataModule
import com.codingpit.muviss.feature.nextpick.ui.di.nextPickUiModule
import com.codingpit.muviss.feature.onboarding.data.di.onboardingDataModule
import com.codingpit.muviss.feature.onboarding.ui.di.onboardingUiModule
import com.codingpit.muviss.feature.profile.data.di.profileDataModule
import com.codingpit.muviss.feature.profile.ui.di.profileUiModule
import com.codingpit.muviss.feature.progress.data.di.progressDataModule
import com.codingpit.muviss.feature.progress.ui.di.progressUiModule
import com.codingpit.muviss.feature.search.data.di.searchDataModule
import com.codingpit.muviss.feature.search.ui.di.searchUiModule
import com.codingpit.muviss.feature.settings.data.di.settingsDataModule
import com.codingpit.muviss.feature.settings.ui.di.settingsUiModule
import com.codingpit.muviss.feature.triage.data.di.triageDataModule
import com.codingpit.muviss.feature.triage.ui.di.triageUiModule
import org.koin.core.module.Module

/** Every Koin module assembled into the app graph. */
val appModules: List<Module> =
    listOf(
        commonModule,
        databaseModule,
        networkModule,
        remoteConfigModule,
        // Before networkModule's consumers resolve it; Android's host overrides it with a Context-built store.
        secretsModule,
        billingModule,
        syncModule,
        // After syncModule: it overrides that module's permissive default
        // EntitlementGate, and Koin's last binding wins.
        billingSyncBridgeModule,
        // After syncModule too: it overrides that module's no-op AccountLocalDataEraser.
        accountDeletionBridgeModule,
        // After syncModule as well: it overrides that module's no-op PendingLocalConversion.
        mutedGenresSyncBridgeModule,
        searchDataModule,
        searchUiModule,
        collectionDataModule,
        // After both syncModule and collectionDataModule: it overrides
        // syncModule's permissive default TitleRefresher, and Koin's last
        // binding wins (same reasoning as billingSyncBridgeModule above).
        collectionSyncBridgeModule,
        collectionUiModule,
        progressDataModule,
        progressUiModule,
        profileDataModule,
        profileUiModule,
        settingsDataModule,
        settingsUiModule,
        triageDataModule,
        triageUiModule,
        coWatchDataModule,
        coWatchUiModule,
        onboardingDataModule,
        onboardingUiModule,
        nextPickDataModule,
        nextPickUiModule,
        reviewPromptModule,
    )
