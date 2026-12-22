package com.codingpit.muviss.ios

import com.codingpit.muviss.awaitMetadataLocale
import com.codingpit.muviss.core.sync.SyncEngine
import com.codingpit.muviss.core.sync.SyncTrigger
import com.codingpit.muviss.feature.collection.api.CollectionApi
import com.codingpit.muviss.feature.progress.api.ProgressApi
import com.codingpit.muviss.feature.settings.api.SettingsApi
import com.codingpit.muviss.runBackgroundEpisodeRefresh
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.ObjCObjectVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import platform.BackgroundTasks.BGAppRefreshTaskRequest
import platform.BackgroundTasks.BGTask
import platform.BackgroundTasks.BGTaskRequest
import platform.BackgroundTasks.BGTaskScheduler
import platform.Foundation.NSDate
import platform.Foundation.NSError

/**
 * iOS counterpart of `:app:androidApp`'s `NewEpisodesScheduler` +
 * `NewEpisodesWorker` pair (EPIC 5). `BGTaskScheduler` has no periodic
 * primitive like `PeriodicWorkRequestBuilder` — every run is a one-shot
 * request that must be re-submitted for the next run, which [handle] does
 * before completing.
 *
 * Resolves `CollectionApi`/`SettingsApi` via [KoinComponent] rather than a
 * constructor for the same reason `NewEpisodesWorker`'s doc comment gives:
 * `BGTaskScheduler`'s launch handler hands back a plain `BGTask`, not
 * anything Koin can construct through. This requires Koin to already be
 * running globally, guaranteed by [IosAppStartup.start] having run first.
 */
object IosBackgroundRefresh : KoinComponent {

    private const val TASK_ID = "com.codingpit.muviss.refresh"
    private const val REPEAT_INTERVAL_SECONDS = 12.0 * 60.0 * 60.0

    private val collectionApi: CollectionApi by inject()
    private val settingsApi: SettingsApi by inject()
    private val progressApi: ProgressApi by inject()
    private val syncEngine: SyncEngine by inject()

    private var runningJob: Job? = null

    /**
     * Must run before the app finishes launching — Apple's own requirement
     * for `registerForTaskWithIdentifier`, satisfied by calling this from
     * [IosAppStartup.start], itself invoked from the thin Swift
     * `AppDelegate.application(_:didFinishLaunchingWithOptions:)`.
     */
    fun register() {
        BGTaskScheduler.sharedScheduler.registerForTaskWithIdentifier(
            identifier = TASK_ID,
            usingQueue = null,
        ) { task ->
            if (task != null) handle(task)
        }
    }

    /**
     * Submits the next run ~12h out (the same interval Android's
     * `NewEpisodesScheduler` uses) unless one is already pending.
     *
     * Called at every launch, so it must *keep* a pending request rather than
     * replace it: replacing pushes the run 12h further out each time the app is
     * opened. The decision is [IosBackgroundRefreshSchedule.shouldSubmit]; the
     * pending list arrives asynchronously, so the submit happens in its callback.
     */
    fun scheduleNext() {
        BGTaskScheduler.sharedScheduler.getPendingTaskRequestsWithCompletionHandler { requests ->
            val pending = requests.orEmpty().mapNotNull { (it as? BGTaskRequest)?.identifier }
            if (IosBackgroundRefreshSchedule.shouldSubmit(pending, TASK_ID, keepExisting = true)) submitNext()
        }
    }

    /**
     * Submits the request for the run after this one, unconditionally. The run has
     * just consumed its request, so there is nothing to keep, and a failed or stale
     * pending query must not leave the app with nothing scheduled.
     */
    @OptIn(ExperimentalForeignApi::class)
    private fun submitNext() {
        val request = BGAppRefreshTaskRequest(identifier = TASK_ID)
        request.earliestBeginDate =
            NSDate(timeIntervalSinceReferenceDate = NSDate().timeIntervalSinceReferenceDate + REPEAT_INTERVAL_SECONDS)
        // submitTaskRequest:error: is an NSError**-style ObjC API; Kotlin/Native
        // surfaces the out-param directly rather than as a thrown exception.
        // Best-effort, same spirit as NewEpisodesWorker's Result.retry(): a
        // failed submit (e.g. too many already-pending requests) just means the
        // next launch's register()+scheduleNext() call tries again.
        memScoped {
            val errorVar = alloc<ObjCObjectVar<NSError?>>()
            BGTaskScheduler.sharedScheduler.submitTaskRequest(request, errorVar.ptr)
        }
    }

    private fun handle(task: BGTask) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        var expired = false
        task.expirationHandler = {
            // The system is taking the time back. Stop, and say so: reporting
            // success for work that was cut short would let it schedule us as if
            // the run had been fine.
            expired = true
            runningJob?.cancel()
        }
        runningJob = scope.launch {
            val newEpisodes = runBackgroundEpisodeRefresh(
                awaitLocale = ::awaitMetadataLocale,
                // First, and ahead of the episode refresh: the refresh is the part
                // that can run long on a big library, and a run cut off at the
                // expiration handler should have spent its time on the user's data
                // (EPIC 40, ADR 0021). It is a Periodic trigger, so the engine sends
                // nothing at all unless the user switched automatic sync on. iOS
                // decides when this runs; the Profile copy says "when the system
                // allows", and there is deliberately no second Info.plist task
                // identifier for it.
                sync = { syncEngine.syncNow(SyncTrigger.Periodic) },
                // Ahead of the notification gate, for the reason
                // `NewEpisodesWorker` gives (EPIC 22): the widget's episode
                // names go stale otherwise, and muting notifications is not a
                // request for that.
                refreshCatalogs = { progressApi.refreshWatchNextCatalogs() },
                notificationsEnabled = { settingsApi.observeNotificationsEnabled().first() },
                findNewEpisodes = { collectionApi.refreshAndFindNewEpisodes() },
            ).getOrDefault(emptyList())
            if (newEpisodes.isNotEmpty()) {
                runCatching { IosNotificationCenter.postNewEpisodeNotifications(newEpisodes) }
            }
            submitNext()
            task.setTaskCompletedWithSuccess(!expired)
        }
    }
}
