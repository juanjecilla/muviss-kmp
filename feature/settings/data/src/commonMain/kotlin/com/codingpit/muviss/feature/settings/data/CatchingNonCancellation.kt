package com.codingpit.muviss.feature.settings.data

import kotlinx.coroutines.CancellationException

/**
 * [runCatching] for a suspend call that must stay cancellable: a [CancellationException] is rethrown, so a
 * caller that left the screen is not handed a "failure" it would then show, report or fall back from.
 * Every other failure becomes a failed [Result], as [runCatching] would have made it.
 */
internal inline fun <T> catchingNonCancellation(block: () -> T): Result<T> = try {
    Result.success(block())
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (@Suppress("TooGenericExceptionCaught") failure: Throwable) {
    Result.failure(failure)
}
