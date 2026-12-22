package com.codingpit.muviss.core.sync

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Carries the reason a sign-in attempt failed from wherever it failed to
 * whatever screen can say so.
 *
 * It needs its own channel because the two ends are far apart: the OAuth code
 * is redeemed at app scope (`MuvissApp`, since the redirect can arrive on a
 * cold start), while the only place that can report anything is the profile
 * screen, which may not exist at that moment. A `Result` has nowhere to go
 * there, so without this the failure is simply dropped.
 *
 * That is not hypothetical. Sign-in shipped broken — the exchange was being
 * cancelled before it ran — and the bug survived three attempts at diagnosis
 * precisely because a failed sign-in looked exactly like a sign-in that had
 * not been tried: the user returns to the app, still signed out, with nothing
 * on screen. See ADR 0014.
 *
 * A typed [SignInFailure] with no free text, so the screen that shows it owns
 * the wording (and its translation). Nothing from a redirect URL or an
 * exception travels through here: an OAuth code exchange can fail with a
 * Ktor/Supabase exception whose message embeds the request URL (see CLAUDE.md,
 * "Network errors are `MetadataError`, never exception text", and issue #90).
 * Report [SignInFailure.Generic] when there is nothing more precise to say.
 *
 * It also knows whether a sign-in this app started is still pending, in memory
 * like the PKCE verifier: a redirect without a code is reported only then.
 */
class SignInFeedback {
    private val state = MutableStateFlow<SignInFailure?>(null)
    private val pending = MutableStateFlow(false)

    /** The last failure, or null when there is nothing to report. Cleared by [consume] once shown. */
    val lastFailure: Flow<SignInFailure?> = state.asStateFlow()

    /** A sign-in page is about to open. */
    fun attemptStarted() {
        pending.value = true
    }

    /** The pending sign-in is no longer waiting for a redirect. */
    fun attemptFinished() {
        pending.value = false
    }

    /** Reports a failure of this app's own sign-in, which ends it. */
    fun report(failure: SignInFailure = SignInFailure.Generic) {
        pending.value = false
        state.value = failure
    }

    /**
     * A redirect came back with no authorization code. Reported only while a sign-in is pending,
     * and only once for it.
     */
    fun redirectedWithoutCode(hasError: Boolean) {
        if (pending.compareAndSet(expect = true, update = false)) {
            state.value = if (hasError) SignInFailure.Declined else SignInFailure.NoCode
        }
    }

    /** Called once the failure has been shown, so it is not repeated on the next recomposition. */
    fun consume() {
        state.value = null
    }
}

/** Why a sign-in attempt did not finish. Structured so the UI chooses the words. */
sealed interface SignInFailure {
    /** Something went wrong and there is nothing of our own to add. */
    data object Generic : SignInFailure

    /** The person closed the sign-in page before finishing (iOS's authentication sheet, #33). */
    data object Cancelled : SignInFailure

    /** The browser round trip never came back within [minutes] (desktop's loopback listener). */
    data class TimedOut(val minutes: Int) : SignInFailure

    /** The redirect came back without an authorization code. */
    data object NoCode : SignInFailure

    /** The provider sent the person back with an error instead of a code. */
    data object Declined : SignInFailure
}
