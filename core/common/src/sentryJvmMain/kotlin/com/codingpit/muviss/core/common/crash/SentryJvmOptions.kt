package com.codingpit.muviss.core.common.crash

import io.sentry.kotlin.multiplatform.SentryEvent
import io.sentry.kotlin.multiplatform.SentryOptions
import io.sentry.Breadcrumb as JvmBreadcrumb
import io.sentry.SentryEvent as JvmSentryEvent
import io.sentry.SentryOptions as JvmSentryOptions
import io.sentry.kotlin.multiplatform.protocol.Breadcrumb as KmpBreadcrumb

/** Copies [options] onto the Java SDK's own, which Android's extend. */
internal fun JvmSentryOptions.applyFrom(options: SentryOptions) {
    dsn = options.dsn
    environment = options.environment
    release = options.release
    dist = options.dist
    @Suppress("DEPRECATION") // its replacement, `dataCollection`, defaults to what this flag says
    isSendDefaultPii = options.sendDefaultPii
    isEnableAutoSessionTracking = options.enableAutoSessionTracking
    // The report describes the kind of device, not the machine it ran on.
    isAttachServerName = false
    // Off in the Java SDK by default, on in the multiplatform one.
    isAttachThreads = options.attachThreads
    setBeforeSend { event, _ ->
        options.beforeSend?.invoke(SentryEvent(event))?.let(event::applyScrubbed)
    }
    setBeforeBreadcrumb { breadcrumb, _ ->
        options.beforeBreadcrumb?.invoke(breadcrumb.toKmp())?.let(breadcrumb::applyScrubbed)
    }
}

/** Writes [scrubbed], made from this same event, onto it. */
internal fun JvmSentryEvent.applyScrubbed(scrubbed: SentryEvent): JvmSentryEvent {
    message?.let { m ->
        m.message = scrubbed.message?.message
        m.formatted = scrubbed.message?.formatted
        m.params = scrubbed.message?.params
    }
    exceptions?.zip(scrubbed.exceptions) { exception, clean ->
        exception.value = clean.value
        exception.mechanism?.let { mechanism ->
            mechanism.description = CrashScrubber.scrubOrNull(mechanism.description)
            mechanism.data = mechanism.data?.let(::scrubMap)
        }
    }
    breadcrumbs = breadcrumbs?.filterNot { isNetworkBreadcrumb(it.type, it.category) }
        ?.zip(scrubbed.breadcrumbs) { breadcrumb, clean -> breadcrumb.applyScrubbed(clean) }
    tags = scrubbed.tags
    // A renamed context is a new entry, and the one it came from must go: the original name and its unsanitized value
    // would otherwise ride along beside the cleaned copy. Removed first, so a cleaned name never loses its new value.
    contexts.entrySet().map { it.key }.filter { it !in scrubbed.contexts }.forEach { contexts.remove(it) }
    scrubbed.contexts.forEach { (name, value) -> contexts.set(name, value) }
    // Only the kind of device is sent (model, OS), nothing that tells one from another.
    serverName = null
    contexts.device?.let { device ->
        device.id = null
        device.name = null
        device.bootTime = null
    }
    contexts.app?.deviceAppHash = null
    debugMeta?.images?.forEach { image ->
        image.codeFile = CrashScrubber.scrubInstallPath(image.codeFile)
        image.debugFile = CrashScrubber.scrubInstallPath(image.debugFile)
    }
    val stacktraces = exceptions.orEmpty().map { it.stacktrace } + threads.orEmpty().map { it.stacktrace }
    stacktraces.flatMap { it?.frames.orEmpty() }.forEach { it.`package` = CrashScrubber.scrubInstallPath(it.`package`) }
    extras = extras?.let(::scrubMap)
    request = null
    user = null
    return this
}

private fun JvmBreadcrumb.toKmp(): KmpBreadcrumb = KmpBreadcrumb(type = type, message = message, category = category, data = data.toMutableMap())

private fun JvmBreadcrumb.applyScrubbed(scrubbed: KmpBreadcrumb): JvmBreadcrumb {
    message = scrubbed.message
    // A scrubbed key is a new entry; the one it came from has to go.
    val clean = scrubbed.getData().orEmpty()
    data.keys.filter { it !in clean }.forEach(::removeData)
    clean.forEach { (key, value) -> setData(key, value) }
    return this
}

@Suppress("UNCHECKED_CAST") // Keys that are Strings stay Strings.
private fun scrubMap(map: Map<String, Any?>): Map<String, Any?> = CrashScrubber.scrubValue(map) as Map<String, Any?>
