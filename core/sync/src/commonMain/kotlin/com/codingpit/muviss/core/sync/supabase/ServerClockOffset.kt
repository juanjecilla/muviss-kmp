package com.codingpit.muviss.core.sync.supabase

import com.codingpit.muviss.core.common.AppClock
import com.codingpit.muviss.core.sync.SyncSession
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * The server's clock as this device reads it (#1236).
 *
 * The server decides whether a `sync_until` claim still grants, with its own clock: its row-level policies compare
 * the claim with `now()`. A device whose clock runs behind would read an expired grant as live, record a cycle over
 * a pull the server filtered to nothing, and believe a lapsed purchase. So the device learns the offset from the
 * `Date` header of the responses it receives, and reads every claim through it.
 *
 * The header has whole seconds, so the offset is good to about a second plus the request's latency.
 *
 * Two reads have no header to go by (#1449): the first one after a cold start, and every one on web, where `Date` is
 * not CORS-safelisted and the browser hides it. Those take the offset from the stored session instead: its expiry was
 * stamped as this device's clock plus the token's lifetime when it was received, and the token's own `exp` says the
 * same moment on the server's clock, so the difference is the offset as it was then ([offsetAtMint]). A header, once
 * seen, wins, because it is newer: the device's clock can have been changed since the token was minted.
 */
internal class ServerClockOffset(private val clock: AppClock) {

    /**
     * Null until a response has been seen. A state holder rather than a `@Volatile` var: responses land on whatever
     * thread the engine uses, and this is common code.
     */
    private val offsetMs = MutableStateFlow<Long?>(null)

    /** Takes the offset from a response's `Date` header. A missing or unreadable one changes nothing. */
    fun observe(dateHeader: String?) {
        val serverNow = dateHeader?.let(::parseHttpDateEpochMs) ?: return
        offsetMs.value = serverNow - clock.nowEpochMs()
    }

    /**
     * [serverEpochMs] — a claim of [session]'s token, or anything the server computed — expressed on this device's
     * clock, to compare with [AppClock.nowEpochMs]. With neither a header nor a usable token it is returned as it is.
     */
    fun toDeviceClock(serverEpochMs: Long, session: SyncSession): Long = serverEpochMs - (offsetMs.value ?: offsetAtMint(session) ?: 0L)

    /**
     * Null when the token or the session does not say, or when the device's clock now reads earlier than it did when
     * the token arrived: it was set back since, so the stamp says nothing about the clock in use. A clock set
     * forward by more than the token's lifetime makes the token read as expired, which grants nothing anyway. A
     * smaller change, either way, leaves the offset wrong by that much until the next header or renewal: accepted, with
     * what it costs, in docs/SYNC.md (#1687).
     */
    private fun offsetAtMint(session: SyncSession): Long? {
        val deviceExpiry = session.expiresAtEpochMs ?: return null
        val token = tokenLifetime(session.accessToken) ?: return null
        val receivedAt = deviceExpiry - (token.expiresAtEpochMs - token.issuedAtEpochMs)
        if (clock.nowEpochMs() < receivedAt) return null
        return token.expiresAtEpochMs - deviceExpiry
    }
}
