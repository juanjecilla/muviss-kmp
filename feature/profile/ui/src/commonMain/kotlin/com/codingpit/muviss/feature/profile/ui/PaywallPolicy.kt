package com.codingpit.muviss.feature.profile.ui

import com.codingpit.muviss.core.billing.Entitlement

/** Which paywall a phone shows. */
internal enum class PaywallKind {
    /** The store SDK's server-driven paywall. */
    Store,

    /** The plain "not available in this build yet" dialog. */
    Fallback,
}

/**
 * The store paywall needs all three: a build that can sell (a store key is compiled in), the remote
 * switch on, and the SDK holding the signed-in user. Missing any, the fallback is shown; it never
 * pretends a purchase is possible. The Unlock button is only offered to a signed-in user, so
 * [loggedIn] being false while the other two are true is the short window before the SDK has been
 * told who the buyer is.
 */
internal fun paywallKind(canSell: Boolean, switchOn: Boolean, loggedIn: Boolean): PaywallKind = if (canSell && switchOn && loggedIn) PaywallKind.Store else PaywallKind.Fallback

/** What the person is told after the store finished a purchase or a restore. */
internal enum class PurchaseOutcome {
    /** The server confirmed the entitlement: sync works. */
    Unlocked,

    /** The store has the purchase but the server has not mirrored it yet; it arrives by itself. */
    Processing,
}

/**
 * Only the server's answer unlocks anything (ADR 0019). A purchase that the store reports but the
 * mirror has not caught up with is *processing*, never a failure: the webhook is asynchronous, and
 * the token refresh that follows it can take a moment. [Entitlement.Inactive] is processing too, for
 * the same reason: right after a purchase the row simply does not exist yet.
 */
internal fun outcomeOf(entitlement: Entitlement): PurchaseOutcome = if (entitlement.isEntitled) PurchaseOutcome.Unlocked else PurchaseOutcome.Processing

/**
 * After the browser checkout opens the purchase is made somewhere the app cannot see, so the app asks the
 * server until its mirror shows the entitlement: [refresh] up to [attempts] times, [pause] between them.
 * Unlocked as soon as one answer is entitled; [PurchaseOutcome.Processing] once the attempts run out, which
 * is not a failure (the person may simply not have paid yet, or the webhook is slow).
 */
internal suspend fun awaitUnlock(attempts: Int, pause: suspend () -> Unit, refresh: suspend () -> Entitlement): PurchaseOutcome {
    repeat(attempts) { attempt ->
        if (outcomeOf(refresh()) == PurchaseOutcome.Unlocked) return PurchaseOutcome.Unlocked
        if (attempt < attempts - 1) pause()
    }
    return PurchaseOutcome.Processing
}
