package com.codingpit.muviss.core.common.crash

import kotlin.concurrent.Volatile

/**
 * Everything the Sentry SDK needs to be told about *this* build, so an event can
 * be matched to the R8 mapping uploaded for it.
 *
 * [release] and [dist] must be the strings the Sentry Gradle plugin stamps on
 * the mapping (`<applicationId>@<versionName>+<versionCode>` and the
 * `versionCode`), or Sentry has no way to know which mapping deobfuscates which
 * trace — see `docs/RELEASING.md`. A blank [dsn] means "not configured": the
 * default for every local and CI build, which then never touches Sentry at all.
 *
 * [isRoutine] names the Routine Failures: handled failures the screen already explains and that say nothing about a
 * defect (no connection, the source down), which [CrashReporter.recordException] drops instead of reporting. It only
 * reaches handled reports; a crash the SDK catches itself is never filtered. `:core:common` cannot see the failure
 * types (`MetadataError` lives in `:models`), so the app supplies the rule; the default reports everything.
 */
data class CrashReportingConfig(
    val dsn: String,
    val environment: String,
    val release: String,
    val dist: String,
    val isRoutine: (Throwable) -> Boolean = { false },
)

/**
 * Seam for crash/error reporting: the Sentry Kotlin Multiplatform SDK on
 * Android/iOS/JVM ([SentryBackend]), and Sentry's browser SDK loaded from
 * Sentry's CDN on JS/Wasm ([WebCrashBackend]) — that SDK publishes no-op web
 * stubs, so the browser install is driven directly instead (#83).
 *
 * The three rules that make this safe to call from anywhere:
 *
 * - **[init] is idempotent.** The first call with a usable DSN starts the SDK;
 *   every later one does nothing. It has to be, because each host now starts
 *   reporting itself, *before* Koin (a crash while the graph is being built is
 *   the one you most want to see), and `MuvissApp()` still calls it as a guard.
 * - **Consent is a runtime switch, not a build-time decision.** [setEnabled]
 *   flips a gate that every outgoing event passes through, so turning the
 *   Settings toggle off takes effect at once, with no restart. See
 *   [CrashReportGate].
 * - **Nothing here throws.** A reporter that can crash the app it is reporting
 *   on is worse than none.
 */
object CrashReporter {
    private val core = CrashReporterCore(platformCrashBackend())

    /**
     * Starts the SDK unless it already is. [enabled] is the stored consent, and
     * only the call that actually starts the SDK gets to set it: a later call is
     * the `MuvissApp()` guard, which has no consent to offer and must not
     * overrule the one the host read.
     */
    fun init(config: CrashReportingConfig, enabled: Boolean) = core.init(config, enabled)

    fun setEnabled(enabled: Boolean) = core.setEnabled(enabled)

    /**
     * Whether this platform has a real reporter — true everywhere now (#83): a
     * [CrashBackend] can still report `false` in principle (see
     * [CrashBackend.isAvailable]'s default), which is what let the Settings
     * screen hide the toggle before web had one.
     */
    val isAvailable: Boolean get() = core.isAvailable

    /** A failure the caller handled and chose to report: Routine Failures are dropped here ([CrashReportingConfig.isRoutine]). */
    fun recordException(throwable: Throwable) = core.recordException(throwable)

    /**
     * A failure nothing caught, from a coroutine that has no one to show it to: it is reported whatever [recordException]
     * would drop, because the app never got to explain it. The consent gate still applies.
     */
    fun recordUncaught(throwable: Throwable) = core.recordUncaught(throwable)

    /**
     * Notes that the app moved to [route], so a later report can say which screen it was on. Only the route's simple
     * class name is kept ([screenNameOf]); arguments are never passed in here by the caller, and never recorded.
     * Gated by the same consent switch as an event, so nothing is noted while reporting is off.
     */
    fun recordNavigation(route: String?) = core.recordNavigation(route)
}

/**
 * The behaviour behind [CrashReporter], separated from the singleton so a test
 * can give it a fake [CrashBackend] and count what reaches the SDK.
 */
internal class CrashReporterCore(private val backend: CrashBackend) {
    private val gate = CrashReportGate()

    @Volatile
    private var started = false

    @Volatile
    private var isRoutine: (Throwable) -> Boolean = { false }

    fun init(config: CrashReportingConfig, enabled: Boolean) {
        if (started || config.dsn.isBlank()) return
        gate.enabled = enabled
        // Marked before the SDK is asked, so a backend that itself calls back
        // in (or a second host thread) cannot start it twice.
        started = true
        isRoutine = config.isRoutine
        runCatching { backend.start(config, gate) }
    }

    val isAvailable: Boolean get() = backend.isAvailable

    fun setEnabled(enabled: Boolean) {
        gate.enabled = enabled
    }

    fun recordException(throwable: Throwable) {
        if (runCatching { isRoutine(throwable) }.getOrDefault(false)) return
        recordUncaught(throwable)
    }

    fun recordUncaught(throwable: Throwable) {
        if (!started || !gate.enabled) return
        runCatching { backend.capture(throwable) }
    }

    fun recordNavigation(route: String?) {
        if (!started || !gate.enabled) return
        val screen = screenNameOf(route)
        runCatching { backend.addBreadcrumb(NAVIGATION_CATEGORY, screen) }
    }
}

/**
 * Whether the person has allowed crash reports. Read by the SDK's `beforeSend`
 * for *every* event — handled exceptions and real crashes alike — so consent is
 * enforced in one place rather than at each call site that might report.
 */
internal class CrashReportGate {
    @Volatile
    var enabled: Boolean = true
}

/** The platform's Sentry, behind the smallest surface [CrashReporterCore] needs. */
internal interface CrashBackend {
    /** Defaults true; no [CrashBackend] this repo ships overrides it false any more (#83). */
    val isAvailable: Boolean get() = true

    fun start(config: CrashReportingConfig, gate: CrashReportGate)

    fun capture(throwable: Throwable)

    /** A breadcrumb trail entry. [message] is already a screen name from [screenNameOf]; backends must not add to it. */
    fun addBreadcrumb(category: String, message: String)
}

internal expect fun platformCrashBackend(): CrashBackend
