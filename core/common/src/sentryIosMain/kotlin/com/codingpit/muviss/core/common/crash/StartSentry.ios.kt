package com.codingpit.muviss.core.common.crash

import cocoapods.Sentry.SentryDebugMeta
import cocoapods.Sentry.SentryException
import cocoapods.Sentry.SentryFrame
import cocoapods.Sentry.SentryMessage
import cocoapods.Sentry.SentryThread
import io.sentry.kotlin.multiplatform.Sentry
import io.sentry.kotlin.multiplatform.SentryEvent
import io.sentry.kotlin.multiplatform.SentryOptions
import io.sentry.kotlin.multiplatform.SentryPlatformOptions
import kotlinx.cinterop.ExperimentalForeignApi
import platform.Foundation.NSCopyingProtocol
import platform.Foundation.NSMutableArray
import platform.Foundation.NSMutableDictionary
import platform.Foundation.NSNull
import platform.Foundation.addEntriesFromDictionary
import platform.Foundation.addObjectsFromArray
import platform.Foundation.setValue
import cocoapods.Sentry.SentryBreadcrumb as CocoaBreadcrumb
import cocoapods.Sentry.SentryEvent as CocoaSentryEvent
import io.sentry.kotlin.multiplatform.protocol.Breadcrumb as KmpBreadcrumb

@OptIn(ExperimentalForeignApi::class)
internal actual fun startSentry(options: SentryOptions) = Sentry.initWithPlatformOptions { it.applyFrom(options) }

/** Copies [options] onto the Cocoa SDK's own. */
@OptIn(ExperimentalForeignApi::class)
internal fun SentryPlatformOptions.applyFrom(options: SentryOptions) {
    setDsn(options.dsn)
    options.environment?.let(::setEnvironment)
    setReleaseName(options.release)
    setDist(options.dist)
    setSendDefaultPii(options.sendDefaultPii)
    setEnableAutoSessionTracking(options.enableAutoSessionTracking)
    setEnableCaptureFailedRequests(options.enableCaptureFailedRequests)
    setBeforeSend { event ->
        event?.let { options.beforeSend?.invoke(SentryEvent(it))?.let(it::applyScrubbed) }
    }
    setBeforeBreadcrumb { breadcrumb ->
        breadcrumb?.let { options.beforeBreadcrumb?.invoke(it.toKmp())?.let(it::applyScrubbed) }
    }
}

/** Writes [scrubbed], made from this same event, onto it. */
@OptIn(ExperimentalForeignApi::class)
internal fun CocoaSentryEvent.applyScrubbed(scrubbed: SentryEvent): CocoaSentryEvent {
    setMessage(
        scrubbed.message?.let { clean ->
            // `formatted` is read-only, so the message is rebuilt.
            SentryMessage(clean.formatted.orEmpty()).apply {
                setMessage(clean.message)
                setParams(clean.params)
            }
        },
    )
    exceptions?.filterIsInstance<SentryException>()?.zip(scrubbed.exceptions) { exception, clean ->
        exception.setValue(clean.value)
        exception.mechanism?.let { mechanism ->
            mechanism.setDesc(CrashScrubber.scrubOrNull(mechanism.desc))
            mechanism.setData(mechanism.data?.let(::scrubMap))
        }
    }
    setBreadcrumbs(
        breadcrumbs?.filterIsInstance<CocoaBreadcrumb>()
            ?.filterNot { isNetworkBreadcrumb(it.type, it.category) }
            ?.zip(scrubbed.breadcrumbs) { breadcrumb, clean -> breadcrumb.applyScrubbed(clean) },
    )
    setTags(scrubbed.tags.toMap())
    // Only the kind of device is sent (model, OS), nothing that tells one from another.
    setContext(contextsWithoutDeviceIdentity(scrubbed.contexts))
    setServerName(null)
    debugMeta?.filterIsInstance<SentryDebugMeta>()?.forEach { it.setCodeFile(CrashScrubber.scrubInstallPath(it.codeFile)) }
    val stacktraces = listOf(stacktrace) +
        exceptions?.filterIsInstance<SentryException>().orEmpty().map { it.stacktrace } +
        threads?.filterIsInstance<SentryThread>().orEmpty().map { it.stacktrace }
    stacktraces.flatMap { it?.frames?.filterIsInstance<SentryFrame>().orEmpty() }.forEach { it.setPackage(CrashScrubber.scrubInstallPath(it.`package`)) }
    setExtra(extra?.let(::scrubMap))
    setRequest(null)
    setUser(null)
    return this
}

/**
 * [contexts] with the device's identity removed: its id, name and boot time, and the app's device hash. Done here
 * whatever Cocoa adds under `sendDefaultPii = false`, which is not verified against a real report, so the guarantee does
 * not depend on the SDK's default. The keys are the spellings Cocoa serializes with.
 */
internal fun contextsWithoutDeviceIdentity(contexts: Map<String, Any?>): Map<Any?, Any?> = buildMap {
    contexts.forEach { (name, value) ->
        val removed = identityKeys[name]
        put(name, if (removed != null && value is Map<*, *>) value.withoutKeys(removed) else value)
    }
}

private val identityKeys = mapOf(
    "app" to setOf("device_app_hash"),
    "device" to setOf("id", "name", "boot_time", "bootTime"),
)

/** Removed in Foundation: a Kotlin copy of the map would turn its booleans into numbers. */
@Suppress("UNCHECKED_CAST") // Passed to Foundation as it is.
private fun Map<*, *>.withoutKeys(keys: Set<String>): Any = NSMutableDictionary().also {
    it.addEntriesFromDictionary(this as Map<Any?, *>)
    keys.forEach(it::removeObjectForKey)
}

@OptIn(ExperimentalForeignApi::class)
private fun CocoaBreadcrumb.toKmp(): KmpBreadcrumb {
    val copied = mutableMapOf<String, Any>()
    data?.forEach { (key, value) -> if (key is String && value != null) copied[key] = value }
    return KmpBreadcrumb(type = type, message = message, category = category, data = copied)
}

// The data is scrubbed here, in Foundation, not taken back from the Kotlin breadcrumb: that one holds a Kotlin copy,
// whose booleans serialize as numbers.
@Suppress("UNCHECKED_CAST") // A dictionary stays one.
@OptIn(ExperimentalForeignApi::class)
private fun CocoaBreadcrumb.applyScrubbed(scrubbed: KmpBreadcrumb): CocoaBreadcrumb {
    setMessage(scrubbed.message)
    data?.let { original ->
        val clean = CrashScrubber.scrubValue(original, FoundationContainers)
        if (clean !== original) setData(clean as Map<Any?, *>)
    }
    return this
}

/** Rebuilds a changed map or list as a Foundation collection holding the original objects, so a boolean stays one. */
private object FoundationContainers : CrashScrubber.ContainerRebuilder {
    @Suppress("UNCHECKED_CAST") // Passed to Foundation as it is.
    override fun map(original: Map<*, *>, changes: Map<Int, Pair<Any?, Any?>>): Any = NSMutableDictionary().also { rebuilt ->
        rebuilt.addEntriesFromDictionary(original as Map<Any?, *>)
        val originalKeys = original.keys.toList()
        // Two passes: every renamed source goes first, then the replacements go in. A replacement can take the key an
        // earlier change wrote, so removing inline would delete an entry already written.
        changes.forEach { (i, change) ->
            val oldKey = originalKeys[i]
            if (oldKey is String && change.first != oldKey) rebuilt.removeObjectForKey(oldKey)
        }
        changes.forEach { (i, change) ->
            val (newKey, newValue) = change
            // Only a String key is scrubbed, so a non-String key is unchanged and may be any object: it is never cast.
            if (originalKeys[i] is String) {
                rebuilt.setValue(newValue ?: NSNull(), forKey = newKey as String)
            } else {
                rebuilt.setObject(newValue ?: NSNull(), forKey = originalKeys[i] as NSCopyingProtocol)
            }
        }
    }

    override fun list(original: List<*>, changes: Map<Int, Any?>): Any = NSMutableArray().also { rebuilt ->
        rebuilt.addObjectsFromArray(original)
        changes.forEach { (index, element) -> rebuilt.replaceObjectAtIndex(index.toULong(), withObject = element ?: NSNull()) }
    }
}

@Suppress("UNCHECKED_CAST") // A dictionary stays one.
private fun scrubMap(map: Map<Any?, *>): Map<Any?, *> = CrashScrubber.scrubValue(map, FoundationContainers) as Map<Any?, *>
