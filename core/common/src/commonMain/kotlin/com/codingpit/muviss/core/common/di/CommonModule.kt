package com.codingpit.muviss.core.common.di

import com.codingpit.muviss.core.common.AppClock
import com.codingpit.muviss.core.common.AppDispatchers
import com.codingpit.muviss.core.common.AppVersion
import com.codingpit.muviss.core.common.DefaultAppDispatchers
import com.codingpit.muviss.core.common.SystemClock
import com.codingpit.muviss.core.common.analytics.AnalyticsTracker
import com.codingpit.muviss.core.common.analytics.NoOpAnalyticsTracker
import com.codingpit.muviss.core.common.connectivity.ConnectivityMonitor
import com.codingpit.muviss.core.common.connectivity.DefaultConnectivityMonitor
import com.codingpit.muviss.core.common.erase.DataEraseFence
import com.codingpit.muviss.core.common.erase.EraseGeneration
import com.codingpit.muviss.core.common.erase.ExportedFiles
import com.codingpit.muviss.core.common.locale.DefaultSystemLocale
import com.codingpit.muviss.core.common.locale.SystemLocale
import com.codingpit.muviss.core.common.motion.SystemMotionPreference
import com.codingpit.muviss.core.common.notifications.NotificationPermissionRequester
import com.codingpit.muviss.core.common.notifications.SystemNotificationSettings
import com.codingpit.muviss.core.common.review.ReviewPrompter
import com.codingpit.muviss.core.common.widget.AppWidgets
import com.codingpit.muviss.core.common.widget.WidgetRefresher
import org.koin.core.module.Module
import org.koin.dsl.module

/** Shared, cross-cutting bindings used by every feature. */
val commonModule: Module = module {
    // Android overrides this from MuvissApplication (EPIC 30, #73).
    single<SystemNotificationSettings> { SystemNotificationSettings.None }
    // Android and iOS bind a real one from their host (EPIC 47); everywhere else nothing needs asking.
    single<NotificationPermissionRequester> { NotificationPermissionRequester.Granted }
    // Android and iOS bind the OS's reduce-motion signal from their host (#394); elsewhere there is none.
    single<SystemMotionPreference> { SystemMotionPreference.None }
    // The store review sheet (#410): Android and iOS bind the real prompter from their host; desktop and web never ask.
    single<ReviewPrompter> { ReviewPrompter.None }
    single<AppDispatchers> { DefaultAppDispatchers() }
    // Delete all data's fence (#965): shared by the eraser and every writer of local data a request fetched.
    single { DataEraseFence() }
    // The erase count the AppFunctions read compares against (#2008); the Device Backup lock advances it.
    single { EraseGeneration() }
    // Android and iOS bind a real one from their host: their export is a file the app keeps (#1547, #1693).
    single<ExportedFiles> { ExportedFiles.None }
    single<AppClock> { SystemClock() }
    single { AppVersion.current }
    single<SystemLocale> { DefaultSystemLocale() }
    // Android overrides this from MuvissApplication: its monitor needs a Context (#249).
    single<ConnectivityMonitor> { DefaultConnectivityMonitor() }
    // No vendor is wired; see AnalyticsTracker's KDoc. `FeatureFlags` is bound
    // by feature/settings/data, which owns the appSettings row it reads.
    single<AnalyticsTracker> { NoOpAnalyticsTracker }
    // Home-screen widgets (EPIC 22). `AppWidgets` delegates per call to
    // whatever the platform host installed at startup, so this binding is
    // correct on every target whether or not one ever does.
    single<WidgetRefresher> { AppWidgets }
}
