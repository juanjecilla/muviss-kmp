package com.codingpit.muviss.core.common.crash

import io.sentry.kotlin.multiplatform.Sentry
import io.sentry.kotlin.multiplatform.SentryEvent
import io.sentry.kotlin.multiplatform.SentryLevel
import io.sentry.kotlin.multiplatform.SentryOptions
import io.sentry.kotlin.multiplatform.protocol.Breadcrumb

/**
 * `platformCrashBackend()`'s `actual`, declared here **once** rather than once
 * per platform (#109): `sentryMain` (see `core/common/build.gradle.kts`) sits
 * in the `dependsOn` closure of android, jvm *and* ios, so a single `actual` in
 * an intermediate source set satisfies all three — the same pattern this
 * project's default hierarchy template already uses for `appleMain` hosting
 * one `actual` for ios/macos/watchos/tvos. (An `actual` per platform file was
 * tried first; the Kotlin/Native metadata compile for the intermediate
 * `iosMain` source set only sees its own `dependsOn` chain, which excluded
 * `sentryMain`, and failed with "Unresolved reference" — moving the `actual`
 * itself into `sentryMain` sidesteps that rather than fighting it.)
 */
internal actual fun platformCrashBackend(): CrashBackend = SentryBackend

/**
 * The one copy of the Sentry [CrashBackend], shared by android/jvm/ios so this
 * file — and the [scrubbed] mapping it drives — is exercised by
 * [SentryEventScrubbingTest] on every platform that ships it, not
 * compile-checked only on two of the three (#109).
 */
internal object SentryBackend : CrashBackend {
    override fun start(config: CrashReportingConfig, gate: CrashReportGate) {
        startSentry(SentryOptions().apply { configure(config, gate) })
    }

    override fun capture(throwable: Throwable) {
        Sentry.captureException(throwable)
    }

    override fun addBreadcrumb(category: String, message: String) {
        val crumb = Breadcrumb()
        crumb.category = category
        crumb.message = message
        crumb.type = "navigation"
        crumb.level = SentryLevel.INFO
        Sentry.addBreadcrumb(crumb)
    }
}

/**
 * Starts the platform's SDK with what [configure] set. The platform's event is
 * the one that is sent, and it has fields [SentryEvent] does not, so each actual
 * runs [configure]'s `beforeSend` and writes the outcome onto that event itself.
 *
 * An option added to [configure] has to be added to the actuals too: the SDK's
 * own mapping from [SentryOptions] does not run on this path. The actuals set
 * the callbacks before the SDK starts, because it can send the report of an
 * earlier run while starting.
 */
internal expect fun startSentry(options: SentryOptions)

/**
 * Every option this app sets, separate from the SDK's start so a test can read
 * them back off a real [SentryOptions] without starting it.
 */
internal fun SentryOptions.configure(config: CrashReportingConfig, gate: CrashReportGate) {
    dsn = config.dsn
    environment = config.environment
    release = config.release
    dist = config.dist
    // Anonymous by promise (docs/PRIVACY.md): no IP, no user, no cookies.
    sendDefaultPii = false
    // Apple only. The app has no use for an event about a failed request
    // (#1668).
    enableCaptureFailedRequests = false
    // The gate is what makes the Settings switch live: it covers
    // captureException *and* the SDK's own uncaught-exception handler.
    beforeSend = { event -> if (gate.enabled) event.scrubbed() else null }
    // The SDK has no common option for its network breadcrumbs (Cocoa's
    // `enableNetworkBreadcrumbs` is not exposed), so they are dropped here,
    // before the SDK stores them.
    beforeBreadcrumb = { breadcrumb -> if (breadcrumb.isNetwork()) null else breadcrumb.scrubbed() }
    // Release-health "session" envelopes bypass beforeSend entirely
    // (they are not events), so the opt-out above cannot stop them —
    // that gap is #125. Nothing in the app reads a crash-free-session
    // rate and there is no Sentry project measuring one, so rather than
    // ship a heartbeat the "Send crash reports" switch cannot silence,
    // this turns the integration off outright. Revisit only alongside
    // wiring up release health for real, and note it stays init-time
    // either way — unlike [gate], it cannot be flipped live.
    enableAutoSessionTracking = false
}

private fun Breadcrumb.isNetwork(): Boolean = isNetworkBreadcrumb(type, category)

/**
 * Runs [CrashScrubber] over every free-text field an event carries — message,
 * exception values, tags, contexts and breadcrumbs.
 *
 * This is the one mapping all three platforms share. Each platform's
 * [startSentry] copies the result onto the event it sends, and handles there what
 * [SentryEvent] has no field for (`request`, `extra`, an exception's mechanism).
 * `exceptions[].type` is the exception's class name, not free text, so it is
 * left alone.
 */
internal fun SentryEvent.scrubbed(): SentryEvent {
    message?.let { m ->
        m.message = CrashScrubber.scrubOrNull(m.message)
        m.formatted = CrashScrubber.scrubOrNull(m.formatted)
        m.params = m.params?.map(CrashScrubber::scrub)
    }
    // The SDK hands these over as mutable lists; edit them in place.
    exceptions.indices.forEach { i -> exceptions[i] = exceptions[i].copy(value = CrashScrubber.scrubOrNull(exceptions[i].value)) }
    // Filtered here too: an event can already hold breadcrumbs that did not
    // pass through [configure]'s `beforeBreadcrumb`.
    breadcrumbs = breadcrumbs.filterNot { it.isNetwork() }.onEach { it.scrubbed() }.toMutableList()
    // tags/contexts are exposed as immutable `Map`s with a setter, not a
    // mutable map to edit in place — reassign rather than mutate.
    tags = tags.entries.associate { (key, value) -> CrashScrubber.scrub(key) to CrashScrubber.scrub(value) }.toMutableMap()
    contexts = CrashScrubber.scrubContexts(contexts)
    // `sendDefaultPii = false` is not enough for "no user identifier": the
    // Android SDK still stamps a per-install `user.id`, and the first real
    // event (2026-10-07) arrived with one. Drop the whole user.
    user = null
    return this
}

internal fun Breadcrumb.scrubbed(): Breadcrumb {
    message = CrashScrubber.scrubOrNull(message)
    // Replaced whole: a scrubbed key is a new entry, and setting it one by one would leave the old one beside it.
    getData()?.let { data ->
        @Suppress("UNCHECKED_CAST") // The keys of a map of String keys are Strings, scrubbed as such.
        setData((CrashScrubber.scrubValue(data.toMap()) as Map<String, Any>).toMutableMap())
    }
    return this
}
