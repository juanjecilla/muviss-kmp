package com.codingpit.muviss.core.sync

import kotlinx.coroutines.flow.Flow

/**
 * The extensibility seam for cloud sync backends (ADR 0009) — mirrors how
 * [com.codingpit.muviss.core.network.MetadataProvider] abstracts TMDB (ADR
 * 0001). `SupabaseSyncBackend` is the only implementation today; a Firebase
 * (or self-hosted) backend plugs in later by implementing this interface —
 * no change to [SyncEngine] or the UI. Shaped around the change-log
 * ([SyncChangeSet], i.e. dirty local rows / changed remote rows), not any
 * backend's native SDK shape, so [SyncEngine] never has to know which
 * backend it's talking to.
 *
 * Auth is anonymous-first ([signInAnonymously]) with an OAuth upgrade
 * ([beginOAuth] / [completeOAuth]) — no backend requires a password, matching
 * this app's "no login required" default (ADR 0002). The email one-time-code
 * flow this interface carried until ADR 0014 is gone: Supabase's free tier
 * refuses to customise the email templates, and its stock ones send a
 * clickable link rather than a typable code, so the flow could not be made to
 * work without paying for a plan or standing up an SMTP provider. See
 * docs/SYNC.md.
 */
interface SyncBackend {
    val id: SyncBackendId

    /**
     * The current session, or null when signed out. Replays its latest
     * value to new subscribers so callers (e.g. [SyncEngine], the profile
     * screen) can read the current state synchronously via `.first()`
     * without racing startup session restoration.
     */
    val session: Flow<SyncSession?>

    /** Starts (or resumes) an anonymous session — no email required, the default entry point. */
    suspend fun signInAnonymously(): Result<SyncSession>

    /**
     * Starts an OAuth sign-in and returns the URL to open in a browser.
     *
     * Two calls rather than one because the user leaves the app in between:
     * the provider's page runs in a browser, and the result comes back as a
     * redirect to [redirectUri] that the platform delivers separately (on
     * Android, an intent into `MainActivity`). Whoever receives that redirect
     * calls [completeOAuth] with its `code` parameter.
     *
     * The implementation holds the PKCE verifier for the attempt, so callers
     * never handle it. One attempt is tracked at a time — starting a second
     * discards the first, which matches what a user tapping the button twice
     * expects.
     */
    suspend fun beginOAuth(provider: OAuthProvider, redirectUri: String): Result<String>

    /** Exchanges the `code` from a [beginOAuth] redirect for a real session. Fails if no attempt is in flight. */
    suspend fun completeOAuth(authCode: String): Result<SyncSession>

    suspend fun signOut()

    /**
     * Pushes local [changes] to the backend. Implementations upsert per
     * row; server-side last-write-wins (on each row's own
     * `updated_at_epoch_ms`) protects against a stale push clobbering a
     * newer remote write that arrived from another device in between — see
     * docs/SYNC.md's schema for how Supabase enforces this without any
     * client-side coordination.
     *
     * A field that is null in a row **must reach the backend as null**: that is
     * how a user clearing a rating or a note propagates. An implementation
     * that omits nulls from its wire format leaves the old value in place on
     * the server, where it comes back to every other device.
     *
     * [SyncEngine] hands over at most [PUSH_CHUNK_ROWS] rows per table per
     * call, and an implementation may split further; nothing may assume a call
     * is atomic across tables.
     *
     * [accountId] is the account the cycle is for. Once the credentials held
     * no longer belong to it (a sign-in during the push), the implementation
     * sends nothing further and fails with [SyncAccountChangedException]: the
     * rows not yet sent stay dirty for their own account (#1313).
     */
    suspend fun push(changes: SyncChangeSet, accountId: String): Result<Unit>

    /**
     * Streams every remote row changed after [after], one page at a time, in
     * the order pages arrive: tables parent-first, and within a table in the
     * backend's own change order.
     *
     * [after] holds, per table, the [SyncCursor] of the last page this device
     * fully applied; a table with no entry is pulled from the beginning. The
     * cursors are **opaque**: the engine stores and returns them and never
     * interprets one, so a backend is free to use a sequence number, a commit
     * timestamp or a token. What it must guarantee is that a cursor only moves
     * forward over rows already delivered, and that a client which stops
     * anywhere and resumes from the last cursor it saw misses nothing.
     *
     * [onPage] is called once per non-empty page and must return before the
     * next is requested; an exception from it fails the pull. A backend has to
     * drain a table until it is *empty*, not until a page comes back short —
     * a server may cap a response below the page size it was asked for, and a
     * short page then means "capped", not "finished".
     *
     * [accountId] is the account the cycle is for; the same rule as [push]
     * applies, so no page of another account's rows is delivered (#1313).
     *
     * A server may answer a request that has no grant with nothing instead of a
     * refusal, and the credentials can be renewed at any point during the pull.
     * The [SyncPullReport] says whether that happened to any table (#1360).
     */
    suspend fun pull(after: Map<SyncTable, SyncCursor>, accountId: String, onPage: suspend (SyncPage) -> Unit): Result<SyncPullReport>

    /**
     * Until when the grant carried by the current session's credentials runs,
     * **as the server will judge it**, in epoch milliseconds — or null when they
     * grant nothing, or there is no session. It is the grant's deadline, not the
     * credentials' own: those expire sooner and are renewed, and a renewal
     * carries whatever grant the server holds then. Credentials past their own expiry grant
     * nothing whatever they claim: the server refuses them, and
     * their renewal may carry no grant. Reads only what the device holds; never
     * touches the network.
     *
     * Since ADR 0019 the server enforces the paid entitlement itself, through a
     * claim stamped into the token, and refuses a push from credentials without
     * one (and answers a pull with nothing at all, indistinguishable from
     * "nothing new"). [SyncEngine] asks this before a cycle so neither of those
     * ever reads as a successful sync. A backend with no server-side gate
     * returns [Long.MAX_VALUE] for any session.
     *
     * The end is in **this device's** clock (#1236): the server decides the
     * grant by its own, so a backend corrects the claim by the server's offset.
     *
     * Read for [accountId] only: null when another account is the one stored (#1415), so a
     * caller that started for one account never judges another's grant.
     */
    suspend fun syncGrantedUntil(accountId: String): Long?

    /**
     * Replaces the session's credentials with fresh ones, so that they carry
     * whatever the server says *now*. Credentials are minted with the grant
     * they had at the time: after a purchase, nothing but new ones lets the
     * account sync (ADR 0019). Fails with [SyncSessionExpiredException] when
     * the session cannot be renewed, which also signs it out.
     */
    suspend fun refreshSession(): Result<SyncSession>

    /**
     * The server's own record of this account's sync entitlement, or null when
     * it has none (the account never paid). This is the mirror the store's
     * webhook writes, readable by its owner only — so a device that never sells
     * (desktop) can still learn that its user paid on a phone. Read for [accountId] only (#1415).
     */
    suspend fun fetchEntitlement(accountId: String): Result<ServerEntitlement?>

    /**
     * Deletes the signed-in **account** and everything the server holds for it,
     * then signs this device out if that account is still the one signed in.
     * Irreversible. The device's own library is not touched here; what happens
     * to it is [SyncEngine.deleteAccount]'s call.
     *
     * [accountId] is the account the person asked to delete. If another one is
     * signed in by the time a request would go out, nothing is sent and this fails with [SyncAccountChangedException].
     *
     * Once the server has confirmed, a failure is only ever [SyncDeletionCleanupException]: the account is
     * gone, and the local session could not be cleared. Any other failure means the server did not confirm.
     */
    suspend fun deleteAccount(accountId: String): Result<Unit>
}

/**
 * A server's record of an account's sync entitlement (ADR 0019): [active] is
 * whether it is granted at all, and [expiresAtEpochMs] when it ends, null for a
 * grant with no end date.
 */
data class ServerEntitlement(val active: Boolean, val expiresAtEpochMs: Long?) {
    fun isActiveAt(nowEpochMs: Long): Boolean = active && (expiresAtEpochMs == null || expiresAtEpochMs > nowEpochMs)
}

/**
 * The tables [SyncEngine] replicates, in the order they are pushed and pulled:
 * parents before the rows that refer to them, so a device that is interrupted
 * midway is left with a title and no ticks rather than ticks for a title it
 * does not have.
 *
 * [cursorKey] is the local table name and what `syncCursor` is keyed by. It is
 * deliberately not a backend's remote table name — those are the backend's own
 * business.
 */
enum class SyncTable(val cursorKey: String) {
    COLLECTION_ENTRY("collectionEntry"),
    EPISODE_PROGRESS("episodeProgress"),
    MEDIA_LIST("mediaList"),
    LIST_ENTRY("listEntry"),
    TRIAGE_DECISION("triageDecision"),
    TRIAGE_SNOOZE("triageSnooze"),
    EPISODE_PLAY("episodePlay"),
    TASTE_PROFILE("tasteProfile"),
}

/**
 * A backend's bookmark in one table's change feed. Opaque by contract — see
 * [SyncBackend.pull]. The engine persists [position] and hands it back; it
 * never compares two cursors or does arithmetic on one.
 */
data class SyncCursor(val position: Long)

/**
 * How a [SyncBackend.pull] that ended without a failure went. [sawEveryRow] is false when a table was found empty by
 * a request whose credentials carried no live grant: rows may be left on the server, and the pull is not a complete
 * one even if the credentials stored by the time it ends do carry a grant.
 */
data class SyncPullReport(val sawEveryRow: Boolean)

/** One page of remote changes for a single [table]: [changes] has only that table's list populated. [cursor] is where the feed stands after this page. */
class SyncPage(val table: SyncTable, val changes: SyncChangeSet, val cursor: SyncCursor)

/**
 * The signed-in account stopped being [expectedAccountId] while a cycle for it
 * was running (#1313). Raised by a backend in place of sending a request with
 * another account's credentials. Carries account ids only, never a token.
 */
class SyncAccountChangedException(val expectedAccountId: String, val currentAccountId: String?) : RuntimeException("The signed-in account changed during a sync")
