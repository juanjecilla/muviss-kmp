package com.codingpit.muviss

import android.app.Application
import android.content.pm.ApplicationInfo
import android.util.Log
import com.codingpit.muviss.backup.RestoredChoices
import com.codingpit.muviss.core.common.connectivity.AndroidConnectivityMonitor
import com.codingpit.muviss.core.common.connectivity.ConnectivityMonitor
import com.codingpit.muviss.core.common.erase.AndroidExportedFiles
import com.codingpit.muviss.core.common.erase.ExportedFiles
import com.codingpit.muviss.core.common.motion.SystemMotionPreference
import com.codingpit.muviss.core.common.notifications.NotificationPermissionRequester
import com.codingpit.muviss.core.common.notifications.SystemNotificationSettings
import com.codingpit.muviss.core.common.review.ReviewPrompter
import com.codingpit.muviss.core.common.secrets.SecretStore
import com.codingpit.muviss.core.common.widget.AppWidgets
import com.codingpit.muviss.core.database.DatabaseDriverFactory
import com.codingpit.muviss.core.database.MuvissDatabase
import com.codingpit.muviss.core.network.tmdb.TmdbFailureTrace
import com.codingpit.muviss.core.secrets.androidSecretStore
import com.codingpit.muviss.core.sync.AutomaticSyncSettings
import com.codingpit.muviss.core.sync.SyncCoordinator
import com.codingpit.muviss.di.appModules
import com.codingpit.muviss.notifications.AndroidNotificationPermissionRequester
import com.codingpit.muviss.notifications.AndroidNotificationSettings
import com.codingpit.muviss.notifications.NewEpisodesNotifier
import com.codingpit.muviss.notifications.NewEpisodesScheduler
import com.codingpit.muviss.review.AndroidReviewPrompter
import com.codingpit.muviss.sync.SyncScheduleController
import com.codingpit.muviss.sync.WorkManagerSyncScheduler
import com.codingpit.muviss.widget.GlanceWidgetRefresher
import com.codingpit.muviss.widget.WidgetMidnightRefresh
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.koin.core.context.GlobalContext
import org.koin.core.context.startKoin
import org.koin.dsl.module

/**
 * Android application entry point.
 *
 * Starts Koin here rather than relying solely on `MuvissApp()`'s
 * `org.koin.compose.KoinApplication` composable, so EPIC 5's
 * `NewEpisodesWorker` can resolve its dependencies even when WorkManager
 * cold-starts this process with no Activity/Compose tree at all (e.g. a
 * periodic run while the app hasn't been opened since boot). Guarded by
 * [GlobalContext.getOrNull] in case something else already started it first.
 *
 * `MuvissApp()` composes its own `KoinApplication` with the same module
 * list; per its doc comment, when a global Koin instance already exists
 * (the normal case once this runs) it reuses that instance instead of
 * starting a second one, so there's exactly one Koin graph either way.
 *
 * Starts crash reporting before anything else (EPIC 26), so it covers this
 * cold-start path too — see [MuvissCrashReporting].
 *
 * It also installs the Glance-backed [WidgetRefresher]
 * [com.codingpit.muviss.core.common.widget.WidgetRefresher] (EPIC 22). This
 * is the first point that has an application `Context`, which is later than
 * the Koin graph that already handed one to the progress repository —
 * `AppWidgets` resolves per call precisely so that ordering does not matter.
 */
private const val TMDB_LOG_TAG = "MuvissTmdb"

class MuvissApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        // First, before Koin: a crash while the graph is built, in a worker that
        // cold-started this process, or before the first frame is the kind this
        // exists to see. It reads the stored opt-out on its own short-lived
        // driver because the graph that owns the database does not exist yet.
        MuvissCrashReporting.start(DatabaseDriverFactory(this))
        if (GlobalContext.getOrNull() == null) {
            startKoin {
                modules(
                    appModules +
                        module {
                            single { DatabaseDriverFactory(this@MuvissApplication) }
                            // The Own TMDB Key lives in the Android Keystore (EPIC 46); KSafe needs a
                            // Context, so this replaces secretsModule's default.
                            single<SecretStore> { androidSecretStore(this@MuvissApplication) }
                            // One requester for both: it knows whether the prompt was ever shown here (#326).
                            val permissions = AndroidNotificationPermissionRequester(this@MuvissApplication)
                            // Settings explains a blocked notification switch (EPIC 30, #73).
                            single<SystemNotificationSettings> { AndroidNotificationSettings(this@MuvissApplication, permissions) }
                            // Turning notifications on asks the OS here, not on first launch (EPIC 47).
                            single<NotificationPermissionRequester> { permissions }
                            // A fresh install takes its animations default from "Remove animations" (#394).
                            single<SystemMotionPreference> { AndroidSystemMotionPreference(this@MuvissApplication) }
                            // The store review sheet (#410) needs the foreground Activity, which MainActivity lends it.
                            single<ReviewPrompter> { AndroidReviewPrompter(this@MuvissApplication) }
                            // Delete all data also removes the last export from the cache (#1547).
                            single<ExportedFiles> { AndroidExportedFiles(cacheDir) }
                            // An offline error retries itself on reconnect (#249).
                            single<ConnectivityMonitor> { AndroidConnectivityMonitor(this@MuvissApplication) }
                            // Debug builds only: the class-name chain of a swallowed
                            // TMDB failure, in logcat (#177). Loaded after
                            // networkModule's no-op, so this binding wins.
                            if (isDebuggable()) {
                                single<TmdbFailureTrace> { TmdbFailureTrace { line -> Log.d(TMDB_LOG_TAG, line) } }
                            }
                        },
                )
            }
        }
        MuvissCrashReporting.followSettings()
        AppWidgets.install(GlanceWidgetRefresher(this))
        NewEpisodesNotifier.ensureChannel(this)
        NewEpisodesScheduler.schedule(this)
        WidgetMidnightRefresh.schedule(this)
        startAutomaticSync()
        finishRestoredChoices()
    }

    /**
     * Confirms the assistant switch for this install (#2011): on the first start of an install, and on the first one
     * after a Device Backup restore, it turns the switch off in the database and then records that it did. Until
     * then the assistant treats the switch as off. A plain UPDATE, not the settings setter: it must not create the
     * settings row on a fresh install, and writing off needs no erase fence.
     */
    private fun finishRestoredChoices() {
        val choices = RestoredChoices.inDirectory(noBackupFilesDir)
        if (choices.confirmed()) return
        val database = GlobalContext.get().get<MuvissDatabase>()
        applicationScope.launch { choices.confirm { database.appSettingsQueries.updateSpecialsLeftInAssistant(false) } }
    }

    private fun isDebuggable(): Boolean = applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0

    private val applicationScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /**
     * Keeps the hourly [com.codingpit.muviss.sync.SyncWorker] in step with the
     * switch, and starts the coordinator so a widget action or anything else
     * that writes while no Activity exists still gets pushed (EPIC 40). Both
     * follow `AutomaticSyncSettings.enabled` and the engine still decides on
     * every run, so this widens nothing the switch forbids.
     */
    private fun startAutomaticSync() {
        val koin = GlobalContext.get()
        koin.get<SyncCoordinator>().start()
        val controller = SyncScheduleController(WorkManagerSyncScheduler(this), koin.get<AutomaticSyncSettings>().enabled)
        applicationScope.launch { controller.run() }
    }
}
