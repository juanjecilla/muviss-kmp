package com.codingpit.muviss.core.billing

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The checkout URL for [appUserId], or null when [baseUrl] cannot be one.
 *
 * [baseUrl] is a RevenueCat Web Purchase Link; for an identified buyer the App User ID is appended as
 * the last path segment. Only `https` is accepted: a link that is not, or has a query or fragment of
 * its own (which the id would land inside), is configuration drift and sells nothing rather than
 * sending a buyer somewhere unexpected. The id is percent-encoded, so no value of it can add a path
 * segment or a query.
 */
fun webCheckoutUrl(baseUrl: String, appUserId: String): String? {
    val base = baseUrl.trim().trimEnd('/')
    if (appUserId.isBlank() || !base.startsWith("https://") || base.length == "https://".length) return null
    if ('?' in base || '#' in base || base.any { it.isWhitespace() }) return null
    return "$base/${percentEncode(appUserId)}"
}

private const val UNRESERVED = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-._~"

private fun percentEncode(value: String): String = buildString {
    for (byte in value.encodeToByteArray()) {
        val c = byte.toInt().toChar()
        if (byte >= 0 && c in UNRESERVED) {
            append(c)
        } else {
            append('%')
            append("0123456789ABCDEF"[(byte.toInt() shr 4) and 0xF])
            append("0123456789ABCDEF"[byte.toInt() and 0xF])
        }
    }
}

/**
 * A [PurchaseGateway] for the targets without a store SDK (desktop, web): it sells through RevenueCat's
 * hosted Web Purchase Link, opened in the system browser, and books the sale to the signed-in account by
 * putting the Supabase user id in the link. Nothing is bought inside the app and no payment data touches
 * it; the entitlement still arrives by the webhook, the `entitlement` row and a fresh token (ADR 0019),
 * which is why the paywall polls [EntitlementProvider.refreshAfterPurchase] after the browser opens.
 *
 * Phones never use this: their hosts bind the store SDK's gateway over it.
 */
class WebCheckoutGateway(private val baseUrl: String) : PurchaseGateway {
    private val url = MutableStateFlow<String?>(null)
    private val loggedInState = MutableStateFlow(false)

    override val isAvailable: Boolean = webCheckoutUrl(baseUrl, "probe") != null

    override val loggedIn: StateFlow<Boolean> = loggedInState.asStateFlow()

    /** The link to open for the signed-in user; null while nobody is signed in. */
    val checkoutUrl: StateFlow<String?> = url.asStateFlow()

    override suspend fun logIn(appUserId: String): Result<Unit> {
        if (!isAvailable) return Result.failure(IllegalStateException("No web checkout link in this build"))
        val link = webCheckoutUrl(baseUrl, appUserId) ?: return Result.failure(IllegalArgumentException("Not a usable user id"))
        url.value = link
        loggedInState.value = true
        return Result.success(Unit)
    }

    override suspend fun logOut(): Result<Unit> {
        url.value = null
        loggedInState.value = false
        return Result.success(Unit)
    }

    /** There is nothing to restore in a browser checkout: the server already knows the purchase. */
    override suspend fun restore(): Result<Unit> = Result.failure(IllegalStateException("Nothing to restore for a web checkout"))
}
