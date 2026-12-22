package com.codingpit.muviss.core.sync.supabase

import com.codingpit.muviss.core.common.AppClock
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * The server's clock as this device reads it (#1236).
 *
 * The server decides whether a `sync_until` claim still grants, with its own clock: its row-level policies compare
 * the claim with `now()`. A device whose clock runs behind would read an expired grant as live, record a cycle over
 * a pull the server filtered to nothing, and believe a lapsed purchase. So the device learns the offset from the
 * `Date` header of the responses it receives, and reads every claim through it.
 *
 * The header has whole seconds, so the offset is good to about a second plus the request's latency. Until a
 * response has been seen the offset is zero, which is the device's own clock, as before: a cold start reads its
 * first grant before any response, so the correction does not cover that read yet (#1449).
 *
 * On web the `Date` header is not CORS-safelisted, so the browser hides it and the offset stays zero there (#1449).
 */
internal class ServerClockOffset(private val clock: AppClock) {

    /** A state holder rather than a `@Volatile` var: responses land on whatever thread the engine uses, and this is common code. */
    private val offsetMs = MutableStateFlow(0L)

    /** Takes the offset from a response's `Date` header. A missing or unreadable one changes nothing. */
    fun observe(dateHeader: String?) {
        val serverNow = dateHeader?.let(::parseHttpDateEpochMs) ?: return
        offsetMs.value = serverNow - clock.nowEpochMs()
    }

    /** [serverEpochMs] — a claim, or anything the server computed — expressed on this device's clock, to compare with [AppClock.nowEpochMs]. */
    fun toDeviceClock(serverEpochMs: Long): Long = serverEpochMs - offsetMs.value
}
