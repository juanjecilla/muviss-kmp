@file:OptIn(ExperimentalEncodingApi::class, ExperimentalTime::class)

package com.codingpit.muviss.core.sync.supabase

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

/**
 * When the `sync_until` claim in a Supabase access token says this account's
 * sync grant ends, as epoch milliseconds, or null when the token carries no
 * such claim — which is how the token hook says "not entitled" (ADR 0019,
 * `supabase/migrations/20261126000000_entitlement.sql`).
 *
 * The payload is read, **not verified**. That is enough for what the client
 * uses it for — deciding whether to ask at all, and whether a refusal is the
 * paywall — because the server verifies the same token on every request and
 * its policies compare the same claim. A forged claim buys a patched client
 * nothing but a 403.
 *
 * Anything malformed (not three segments, not base64url, not JSON, a claim
 * that is not an ISO-8601 instant) reads as no claim: fail closed.
 */
internal fun syncUntilClaimEpochMs(accessToken: String): Long? {
    val raw = (claimsOf(accessToken)?.get(SYNC_UNTIL_CLAIM) as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull ?: return null
    return parseInstantEpochMs(raw)
}

/** When the server minted and will expire an access token, both on the **server's** clock (the JWT's `iat` and `exp`). */
internal class TokenLifetime(val issuedAtEpochMs: Long, val expiresAtEpochMs: Long)

/** The token's [TokenLifetime], or null when either claim is missing or malformed. Read, not verified, like [syncUntilClaimEpochMs]. */
internal fun tokenLifetime(accessToken: String): TokenLifetime? {
    val claims = claimsOf(accessToken) ?: return null
    val issuedAt = claims.epochSeconds("iat") ?: return null
    val expiresAt = claims.epochSeconds("exp") ?: return null
    return TokenLifetime(issuedAtEpochMs = issuedAt * MILLIS_PER_SECOND, expiresAtEpochMs = expiresAt * MILLIS_PER_SECOND)
}

private fun JsonObject.epochSeconds(claim: String): Long? = (this[claim] as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull

private fun claimsOf(accessToken: String): JsonObject? {
    val payload = accessToken.split('.').takeIf { it.size == JWT_SEGMENTS }?.get(1) ?: return null
    return runCatching { Json.parseToJsonElement(jwtSegment.decode(payload).decodeToString()) }.getOrNull() as? JsonObject
}

/** An ISO-8601 instant — `2026-11-09T00:16:15Z` from the hook, `2026-11-09T00:16:15.289+00:00` from PostgREST — as epoch milliseconds, or null. */
internal fun parseInstantEpochMs(raw: String): Long? = runCatching { Instant.parse(raw).toEpochMilliseconds() }.getOrNull()

private val httpDateMonths = listOf("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec")

/**
 * An RFC 9110 HTTP-date (`Tue, 15 Nov 1994 08:12:31 GMT`, the `Date` response header) as epoch milliseconds, or
 * null. Whole seconds, as the header has them. Only the IMF-fixdate form is read: that is what Supabase sends.
 */
internal fun parseHttpDateEpochMs(raw: String): Long? {
    val parts = raw.trim().split(' ').filter { it.isNotEmpty() }
    if (parts.size != 6 || parts[5] != "GMT") return null
    val day = parts[1].toIntOrNull() ?: return null
    val month = httpDateMonths.indexOf(parts[2]).takeIf { it >= 0 } ?: return null
    val year = parts[3].toIntOrNull() ?: return null
    val iso = "${year.toString().padStart(4, '0')}-${(month + 1).toString().padStart(2, '0')}-${day.toString().padStart(2, '0')}T${parts[4]}Z"
    return parseInstantEpochMs(iso)
}

/** JWT segments are base64url with the padding stripped (RFC 7515 §2); tolerate it being present anyway. */
private val jwtSegment = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT_OPTIONAL)

private const val JWT_SEGMENTS = 3
private const val MILLIS_PER_SECOND = 1000L
private const val SYNC_UNTIL_CLAIM = "sync_until"
