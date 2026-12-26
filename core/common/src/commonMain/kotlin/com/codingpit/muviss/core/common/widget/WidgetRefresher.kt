package com.codingpit.muviss.core.common.widget

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * Tells the platform's home-screen widgets that what they are showing has
 * changed (EPIC 22).
 *
 * A widget renders in a surface the app does not own and cannot recompose: an
 * Android `AppWidgetHost` process, or an iOS widget extension. Neither
 * observes a `Flow`. Something has to push, and the honest place to push from
 * is the write itself — [com.codingpit.muviss.core.common.AppClock]-style, a
 * seam rather than a direct call, so `:core:common` never learns what Glance
 * or WidgetKit are.
 *
 * Implementations must be cheap and must not throw: a failed widget refresh
 * is a stale row on a home screen, and it may not become a failed tick.
 */
fun interface WidgetRefresher {
    /** The widgets' data changed: re-render, and retire any Undo left from an earlier tick. */
    suspend fun refresh()

    /**
     * Only what the widgets show changed, such as a preference: re-render and keep a pending Undo (#1976).
     * Defaults to [refresh], so an implementation with no Undo of its own needs nothing.
     */
    suspend fun redraw() = refresh()
}

/**
 * Marks a coroutine that runs inside a database transaction which has not committed yet (#1375).
 *
 * A write made under it must not refresh the widgets: a refresh read now would see the write before the commit, and a
 * rollback would leave the widget showing a change that never happened. The transaction's owner refreshes once, after
 * its commit, so nothing is missed.
 */
class OpenTransaction : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<OpenTransaction>
}

/**
 * Runs a write on [context], then refreshes the widgets, which is the one place a write that changes a widget gets
 * its refresh. Inside an [OpenTransaction] the refresh is skipped; the owner of that transaction refreshes after it
 * commits.
 *
 * The refresh runs inside the same block as the write, under [NonCancellable]: a caller cancelled between the commit
 * and the hand-back would otherwise throw out of `withContext` with the change committed and never shown (#1375).
 * A failed write throws before reaching the refresh, so a rollback still refreshes nothing.
 */
suspend fun <T> WidgetRefresher.refreshingAfter(context: CoroutineContext, write: suspend () -> T): T = updatingAfter(context, write, WidgetRefresher::refresh)

/** [refreshingAfter] for a write that changes only how the widgets render, so it calls [WidgetRefresher.redraw]. */
suspend fun <T> WidgetRefresher.redrawingAfter(context: CoroutineContext, write: suspend () -> T): T = updatingAfter(context, write, WidgetRefresher::redraw)

private suspend fun <T> WidgetRefresher.updatingAfter(
    context: CoroutineContext,
    write: suspend () -> T,
    update: suspend WidgetRefresher.() -> Unit,
): T = withContext(context) {
    val result = write()
    if (coroutineContext[OpenTransaction] == null) withContext(NonCancellable) { update() }
    result
}

/** The implementation on every target with no home screen to speak of — desktop and web. */
object NoOpWidgetRefresher : WidgetRefresher {
    override suspend fun refresh() = Unit
}

/**
 * The process-wide refresher, delegating to whatever the platform host
 * installed at startup.
 *
 * The indirection exists because of *when* things happen rather than where.
 * The Glance refresher needs an Android `Context`, which only
 * `MuvissApplication.onCreate` has, and iOS's needs nothing until
 * `IosAppStartup.start()` runs — both later than the Koin graph that has
 * already handed a [WidgetRefresher] to the repository. Resolving the
 * delegate per call rather than per binding makes that ordering irrelevant,
 * and leaves the four other targets on [NoOpWidgetRefresher] with nothing to
 * configure.
 *
 * This is the same shape as
 * [CrashReporter][com.codingpit.muviss.core.common.crash.CrashReporter]: one
 * seam, configured once at startup by the host that knows the platform.
 */
object AppWidgets : WidgetRefresher {

    private var installed: WidgetRefresher = NoOpWidgetRefresher

    /** Called once by a platform host at startup. Later calls replace the previous refresher. */
    fun install(refresher: WidgetRefresher) {
        installed = refresher
    }

    /** Restores the no-op — for tests, and for a host tearing down. */
    fun reset() {
        installed = NoOpWidgetRefresher
    }

    override suspend fun refresh() = installed.refresh()

    override suspend fun redraw() = installed.redraw()
}
