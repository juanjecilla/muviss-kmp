package com.codingpit.muviss.core.sync.supabase

import com.codingpit.muviss.core.common.AppClock
import com.codingpit.muviss.core.sync.CollectionEntryChange
import com.codingpit.muviss.core.sync.EpisodePlayChange
import com.codingpit.muviss.core.sync.EpisodeProgressChange
import com.codingpit.muviss.core.sync.ListEntryChange
import com.codingpit.muviss.core.sync.MediaListChange
import com.codingpit.muviss.core.sync.OAuthProvider
import com.codingpit.muviss.core.sync.PULL_PAGE_ROWS
import com.codingpit.muviss.core.sync.PUSH_CHUNK_ROWS
import com.codingpit.muviss.core.sync.ServerEntitlement
import com.codingpit.muviss.core.sync.SyncAccountChangedException
import com.codingpit.muviss.core.sync.SyncBackend
import com.codingpit.muviss.core.sync.SyncBackendId
import com.codingpit.muviss.core.sync.SyncChangeSet
import com.codingpit.muviss.core.sync.SyncCursor
import com.codingpit.muviss.core.sync.SyncDeletionCleanupException
import com.codingpit.muviss.core.sync.SyncPage
import com.codingpit.muviss.core.sync.SyncSession
import com.codingpit.muviss.core.sync.SyncSessionExpiredException
import com.codingpit.muviss.core.sync.SyncSessionStore
import com.codingpit.muviss.core.sync.SyncTable
import com.codingpit.muviss.core.sync.SyncWriteRefusedException
import com.codingpit.muviss.core.sync.TasteProfileItemChange
import com.codingpit.muviss.core.sync.TriageDecisionChange
import com.codingpit.muviss.core.sync.TriageSnoozeChange
import com.codingpit.muviss.core.sync.companion.CompanionBackend
import com.codingpit.muviss.core.sync.companion.SupabaseCompanionBackend
import com.codingpit.muviss.core.sync.newPkcePair
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpSend
import io.ktor.client.plugins.plugin
import io.ktor.http.HttpHeaders
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.KSerializer

/**
 * Supabase implementation of [SyncBackend]: Ktor against PostgREST +
 * GoTrue's REST APIs directly rather than the `supabase-kt` SDK (ADR 0009 —
 * this is ~6 endpoints total, and `supabase-kt`'s wasmJs target was beta at
 * time of writing).
 *
 * Session restoration from [sessionStore] is deferred to the first access
 * of [session] (via [ensureRestored], a `Mutex`-guarded lazy suspend init)
 * rather than done eagerly in an `init` block, the same pattern
 * `DatabaseFactory.web.kt`'s `SchemaEnsuringDriver` uses for the same
 * reason: reading from SQLDelight is suspend-shaped (`generateAsync`, ADR
 * 0008's amendment), and constructors can't call suspend functions.
 */
internal class SupabaseSyncBackend(
    client: HttpClient,
    baseUrl: String,
    anonKey: String,
    private val sessionStore: SyncSessionStore,
    private val clock: AppClock,
) : SyncBackend,
    SupabaseTokenSource {

    override val id: SyncBackendId = SyncBackendId.SUPABASE

    private val serverClock = ServerClockOffset(clock)

    init {
        // Every response of this client teaches the device the server's time (#1236). Installed on the shared client, so
        // the companion backend's requests teach it too.
        client.plugin(HttpSend).intercept { request ->
            execute(request).also { call -> serverClock.observe(call.response.headers[HttpHeaders.Date]) }
        }
    }

    private val auth = SupabaseAuthClient(client, baseUrl, anonKey)
    private val postgrest = SupabasePostgrestClient(client, baseUrl, anonKey)
    private val functions = SupabaseFunctionsClient(client, baseUrl, anonKey)

    /**
     * Co-watch's backend over this one's PostgREST client and tokens (EPIC 41).
     *
     * Built here rather than in the Koin module so both share a single
     * [SupabasePostgrestClient] and therefore a single [HttpClient] and session:
     * a second client would mean a second refresh path racing this one for the
     * refresh token GoTrue rotates.
     */
    internal fun companionBackend(): CompanionBackend = SupabaseCompanionBackend(postgrest, this)

    private val sessionState = MutableStateFlow<SyncSession?>(null)
    private val restoreMutex = Mutex()
    private val refreshMutex = Mutex()

    /** Test checkpoint: runs when a sign-out or a confirmed deletion finds a renewal holding [refreshMutex] and waits for it. */
    internal var onClearWaitingForRefresh: () -> Unit = {}
    private var restored = false

    /** The PKCE verifier for the OAuth attempt currently in flight, if any. See [beginOAuth]. */
    private var pendingVerifier: String? = null

    override val session: Flow<SyncSession?> = flow {
        ensureRestored()
        emitAll(sessionState)
    }

    /**
     * A sign-in saves under [refreshMutex], the lock a renewal holds across its HTTP call (#1360, #1416).
     * Unlocked, a renewal for the previous account that was in flight would land after this save and put the
     * device back on that account, undoing a sign-in the person just completed. The exchange itself is not
     * locked: only the save is ordered against renewals.
     */
    override suspend fun signInAnonymously(): Result<SyncSession> = runCatching {
        auth.signInAnonymously().toSession().also { saveSignIn(it) }
    }

    override suspend fun beginOAuth(provider: OAuthProvider, redirectUri: String): Result<String> = runCatching {
        val (verifier, challenge) = newPkcePair()
        // Kept in memory only. Persisting it would mean another migration for
        // a value that lives for the seconds the browser is open; the cost is
        // that a process death mid-sign-in loses the attempt, which surfaces
        // as completeOAuth's "no sign-in is in progress" and is fixed by
        // tapping the button again.
        pendingVerifier = verifier
        auth.authorizeUrl(provider = provider, redirectUri = redirectUri, codeChallenge = challenge)
    }

    override suspend fun completeOAuth(authCode: String): Result<SyncSession> = runCatching {
        val verifier = pendingVerifier ?: error("No sign-in is in progress — start again from the profile screen")
        val session = auth.exchangeOAuthCode(authCode = authCode, codeVerifier = verifier).toSession()
        // Single-use, whether or not the exchange succeeded: a verifier that
        // has been sent once must never be reused against a second code.
        pendingVerifier = null
        saveSignIn(session)
        session
    }.onFailure { pendingVerifier = null }

    /** [persist] under [refreshMutex]: see [signInAnonymously]. */
    private suspend fun saveSignIn(session: SyncSession) = refreshMutex.withLock { persist(session) }

    // Under the refresh lock: a refresh already in flight would otherwise finish after this and
    // persist() its new session, signing the device back in after the person chose to leave (#645).
    override suspend fun signOut() = withRefreshLockToClear {
        ensureRestored()
        sessionState.value?.let { current -> runCatching { auth.signOut(current.accessToken) } }
        sessionState.value = null
        sessionStore.clear()
    }

    /** [refreshMutex] for a session clear, telling [onClearWaitingForRefresh] when a renewal holds it. */
    private suspend fun withRefreshLockToClear(block: suspend () -> Unit) {
        if (!refreshMutex.tryLock()) {
            onClearWaitingForRefresh()
            refreshMutex.lock()
        }
        try {
            block()
        } finally {
            refreshMutex.unlock()
        }
    }

    /**
     * Parents before children, and at most [PUSH_CHUNK_ROWS] rows per request.
     * Each request refreshes and retries on its own (see [withAccessToken]) —
     * retrying the whole push after a 401 on chunk seven would re-send the six
     * that already landed.
     */
    override suspend fun push(changes: SyncChangeSet, accountId: String): Result<Unit> = runCatching {
        pushRows(TABLE_COLLECTION_ENTRY, changes.collectionEntries, CollectionEntryChange.serializer(), accountId)
        pushRows(TABLE_EPISODE_PROGRESS, changes.episodeProgress, EpisodeProgressChange.serializer(), accountId)
        pushRows(TABLE_MEDIA_LIST, changes.mediaLists, MediaListChange.serializer(), accountId)
        pushRows(TABLE_LIST_ENTRY, changes.listEntries, ListEntryChange.serializer(), accountId)
        pushRows(TABLE_TRIAGE_DECISION, changes.triageDecisions, TriageDecisionChange.serializer(), accountId)
        pushRows(TABLE_TRIAGE_SNOOZE, changes.triageSnoozes, TriageSnoozeChange.serializer(), accountId)
        pushRows(TABLE_EPISODE_PLAY, changes.episodePlays, EpisodePlayChange.serializer(), accountId)
        pushRows(TABLE_TASTE_PROFILE, changes.tasteProfileItems, TasteProfileItemChange.serializer(), accountId)
    }

    /**
     * A push for whoever is signed in right now. Not for a sync cycle: a cycle
     * pins the account it started for (see [push] with an account). Kept for the
     * tests that drive this backend directly.
     */
    internal suspend fun push(changes: SyncChangeSet): Result<Unit> = runCatching { signedInAccountId() }.fold(
        onSuccess = { push(changes, it) },
        onFailure = { Result.failure(it) },
    )

    /**
     * A row-level-security refusal is surfaced as [SyncWriteRefusedException]
     * rather than a plain HTTP failure: since ADR 0019 it is what the server
     * answers a push from a token without a live `sync_until` claim, which the
     * engine shows as the paywall. Whether this particular refusal *was* that
     * is the engine's to decide (see [SyncWriteRefusedException]).
     */
    private suspend fun <T> pushRows(table: String, rows: List<T>, serializer: KSerializer<T>, accountId: String) {
        rows.chunked(PUSH_CHUNK_ROWS).forEach { chunk ->
            try {
                withAccessTokenOf(accountId) { token -> postgrest.upsert(table, token, chunk, serializer) }
            } catch (refused: SupabaseHttpException) {
                if (refused.isRowLevelSecurityRefusal) throw SyncWriteRefusedException(refused)
                throw refused
            }
        }
    }

    override suspend fun pull(after: Map<SyncTable, SyncCursor>, accountId: String, onPage: suspend (SyncPage) -> Unit): Result<Unit> = runCatching {
        for (table in SyncTable.entries) {
            val start = after[table]?.position ?: 0L
            when (table) {
                SyncTable.COLLECTION_ENTRY -> drain(RemoteTable(table, TABLE_COLLECTION_ENTRY, CollectionEntryChange.serializer()) { SyncChangeSet(collectionEntries = it) }, start, accountId, onPage)
                SyncTable.EPISODE_PROGRESS -> drain(RemoteTable(table, TABLE_EPISODE_PROGRESS, EpisodeProgressChange.serializer()) { SyncChangeSet(episodeProgress = it) }, start, accountId, onPage)
                SyncTable.MEDIA_LIST -> drain(RemoteTable(table, TABLE_MEDIA_LIST, MediaListChange.serializer()) { SyncChangeSet(mediaLists = it) }, start, accountId, onPage)
                SyncTable.LIST_ENTRY -> drain(RemoteTable(table, TABLE_LIST_ENTRY, ListEntryChange.serializer()) { SyncChangeSet(listEntries = it) }, start, accountId, onPage)
                SyncTable.TRIAGE_DECISION -> drain(RemoteTable(table, TABLE_TRIAGE_DECISION, TriageDecisionChange.serializer()) { SyncChangeSet(triageDecisions = it) }, start, accountId, onPage)
                SyncTable.TRIAGE_SNOOZE -> drain(RemoteTable(table, TABLE_TRIAGE_SNOOZE, TriageSnoozeChange.serializer()) { SyncChangeSet(triageSnoozes = it) }, start, accountId, onPage)
                SyncTable.EPISODE_PLAY -> drain(RemoteTable(table, TABLE_EPISODE_PLAY, EpisodePlayChange.serializer()) { SyncChangeSet(episodePlays = it) }, start, accountId, onPage)
                SyncTable.TASTE_PROFILE -> drain(RemoteTable(table, TABLE_TASTE_PROFILE, TasteProfileItemChange.serializer()) { SyncChangeSet(tasteProfileItems = it) }, start, accountId, onPage)
            }
        }
    }

    /** A pull for whoever is signed in right now; see [push] for why this exists beside the pinned one. */
    internal suspend fun pull(after: Map<SyncTable, SyncCursor>, onPage: suspend (SyncPage) -> Unit): Result<Unit> = runCatching { signedInAccountId() }.fold(
        onSuccess = { pull(after, it, onPage) },
        onFailure = { Result.failure(it) },
    )

    /**
     * The token's `sync_until` claim (ADR 0019), on this device's clock: the server's clock decides the grant, so the claim
     * is read through [serverClock] (#1236). See [syncUntilClaimEpochMs] for why reading it unverified is enough.
     */
    override suspend fun syncGrantedUntil(): Long? {
        ensureRestored()
        val current = sessionState.value ?: return null
        // A token past its expiry grants nothing, whatever its claim: the server rejects it before
        // reading the claim, and its renewal may carry none. Only actual expiry counts here, not the
        // renewal leeway: a token close to expiry is still honoured (the check after a pull relies on
        // that), and renewing early before a discard or merge is the engine's job.
        // Device-relative by construction: toSession() stamps it from this device's clock plus the lifetime
        // GoTrue gave, so it is compared with the device clock and not with the server's.
        val expiresAt = current.expiresAtEpochMs
        if (expiresAt != null && clock.nowEpochMs() >= expiresAt) return null
        return syncUntilClaimEpochMs(current.accessToken)?.let(serverClock::toDeviceClock)
    }

    override suspend fun refreshSession(): Result<SyncSession> = runCatching {
        ensureRestored()
        val current = sessionState.value ?: error("Sync attempted while signed out")
        renewSession(replacing = current.accessToken)
    }

    override suspend fun fetchEntitlement(): Result<ServerEntitlement?> = runCatching {
        val row = withAccessToken { token -> postgrest.selectEntitlement(token) } ?: return@runCatching null
        val expiresAt = row.expiresAt?.let { raw -> parseInstantEpochMs(raw) ?: error("entitlement.expires_at is not an ISO-8601 instant") }
        ServerEntitlement(active = row.active, expiresAtEpochMs = expiresAt)
    }

    /**
     * Deletes [accountId], then forgets the session **locally only**, and only
     * if it is still that account's. No `/logout`: the user and its sessions are
     * already gone server-side, and the access token (valid for up to an hour
     * longer) now addresses rows that no longer exist — a push with it would be
     * a 409 on the missing user.
     *
     * The clear waits for the refresh lock, as [signOut] does (#645): a renewal
     * already in flight would otherwise land after it and save the deleted
     * account's credentials again. Only the clear: a 401 on the call renews the
     * session once through [renewSession], which takes the same lock (and, if
     * the refresh token is rejected, clears the session and fails).
     */
    override suspend fun deleteAccount(accountId: String): Result<Unit> {
        val serverDeleted = runCatching { deleteOnServer(accountId) }
        if (serverDeleted.isFailure) return serverDeleted
        // The server has deleted the account. A cancellation from here on must not turn that into a failure,
        // or the engine skips erasing the library and recording its owner. A local clear that fails after the
        // confirmation is reported as its own failure (#1254): the session is already gone from memory, and the
        // engine must still erase the library rather than read the deletion as failed.
        return withContext(NonCancellable) {
            runCatching { withRefreshLockToClear { if (sessionState.value?.userId == accountId) clearSession() } }
                .fold(
                    onSuccess = { Result.success(Unit) },
                    onFailure = { cleanup -> Result.failure(SyncDeletionCleanupException(cleanup)) },
                )
        }
    }

    private suspend fun deleteOnServer(accountId: String) {
        // Not withAccessToken: its 401 retry takes whatever session is stored by then, and a sign-in
        // while the first request was out would make the retry delete that other account. Every
        // request here carries the account that asked, and the session is cleared only if it is
        // still that account's.
        val token = requireAccessToken()
        val account = sessionState.value?.takeIf { it.accessToken == token }?.userId ?: error(ACCOUNT_CHANGED_DURING_DELETION)
        // The engine checked the account before calling in, but a sign-in can land in between.
        check(account == accountId) { ACCOUNT_CHANGED_DURING_DELETION }
        try {
            functions.deleteAccount(token)
        } catch (e: SupabaseHttpException) {
            if (e.status != HTTP_UNAUTHORIZED) throw e
            val renewed = renewSession(replacing = token)
            check(renewed.userId == account) { ACCOUNT_CHANGED_DURING_DELETION }
            functions.deleteAccount(renewed.accessToken)
        }
    }

    /** One synced table as this backend addresses it: its seam name, its PostgREST name, and how its rows decode and wrap into a [SyncChangeSet]. */
    private class RemoteTable<T>(
        val table: SyncTable,
        val remoteName: String,
        val serializer: KSerializer<T>,
        val wrap: (List<T>) -> SyncChangeSet,
    )

    /**
     * Pages through one table by `server_seq` until a page comes back **empty**.
     *
     * Not until one comes back short: Supabase's `max_rows` cuts a response
     * silently, at a value this client cannot know, so a page smaller than
     * [PULL_PAGE_ROWS] is as likely to mean "capped" as "finished". Stopping on
     * a short page would silently drop everything past the cap. It costs one
     * extra, empty request per table per sync.
     *
     * The order is verified rather than trusted: a server that ignored `order`
     * would hand back an arbitrary subset, and taking its highest `server_seq`
     * as the cursor would skip the rest for good.
     */
    private suspend fun <T> drain(remote: RemoteTable<T>, start: Long, accountId: String, onPage: suspend (SyncPage) -> Unit) {
        var position = start
        while (true) {
            val rows = withAccessTokenOf(accountId) { token -> postgrest.selectPage(remote.remoteName, token, position, PULL_PAGE_ROWS, remote.serializer) }
            if (rows.isEmpty()) return
            val ascending = rows.zipWithNext().all { (previous, next) -> previous.serverSeq < next.serverSeq }
            check(ascending && rows.first().serverSeq > position) { "${remote.remoteName} was not returned in ascending server_seq order past $position" }
            position = rows.last().serverSeq
            onPage(SyncPage(remote.table, remote.wrap(rows.map { it.value }), SyncCursor(position)))
        }
    }

    private suspend fun ensureRestored() {
        if (restored) return
        restoreMutex.withLock {
            if (restored) return
            sessionState.value = sessionStore.load()
            restored = true
        }
    }

    /**
     * Runs [block] with a live access token, refreshing first if the stored
     * one is about to expire and once more if the server rejects it anyway.
     *
     * Both halves are needed. The proactive half is what keeps day-to-day
     * sync alive, since Supabase tokens last about an hour; the reactive
     * half covers the cases the expiry stamp cannot predict — a device clock
     * that is wrong, or a token revoked server-side before its time. Retrying
     * is safe because every caller is idempotent: PostgREST upserts
     * `merge-duplicates`, a pull is a read, and a second `delete-account` for a
     * user the first one already deleted is a 401 rather than a second delete.
     */
    override suspend fun <T> withAccessToken(block: suspend (String) -> T): T {
        val token = requireAccessToken()
        return try {
            block(token)
        } catch (e: SupabaseHttpException) {
            if (e.status != HTTP_UNAUTHORIZED) throw e
            block(renewSession(replacing = token).accessToken)
        }
    }

    override fun grantLeftMs(token: String): Long = syncUntilClaimEpochMs(token)?.let { serverClock.toDeviceClock(it) - clock.nowEpochMs() } ?: 0L

    /**
     * [withAccessToken] for a request that belongs to [accountId] (#1313). A
     * cycle reaches the backend through here with the account it started for,
     * so a sign-in in the meantime leaves the rest of that cycle unsent rather
     * than signed with the new account's token. Both the stored session and any
     * renewal are checked against [accountId]; a renewal is never used for a
     * different one.
     */
    private suspend fun <T> withAccessTokenOf(accountId: String, block: suspend (String) -> T): T {
        val token = requireAccessTokenOf(accountId)
        return try {
            block(token)
        } catch (e: SupabaseHttpException) {
            if (e.status != HTTP_UNAUTHORIZED) throw e
            block(renewedTokenOf(accountId, replacing = token))
        }
    }

    private suspend fun requireAccessTokenOf(accountId: String): String {
        ensureRestored()
        val current = ownedBy(accountId)
        val expiresAt = current.expiresAtEpochMs ?: return current.accessToken
        if (clock.nowEpochMs() < expiresAt - REFRESH_LEEWAY_MS) return current.accessToken
        return renewedTokenOf(accountId, replacing = current.accessToken)
    }

    private suspend fun renewedTokenOf(accountId: String, replacing: String): String = ownedBy(accountId, renewSession(replacing)).accessToken

    /** The stored session, provided it still belongs to [accountId]. */
    private fun ownedBy(accountId: String): SyncSession = ownedBy(accountId, sessionState.value)

    private fun ownedBy(accountId: String, session: SyncSession?): SyncSession {
        val current = session ?: throw SyncAccountChangedException(expectedAccountId = accountId, currentAccountId = null)
        if (current.userId != accountId) throw SyncAccountChangedException(expectedAccountId = accountId, currentAccountId = current.userId)
        return current
    }

    /** The account signed in right now, for the convenience overloads above. */
    private suspend fun signedInAccountId(): String {
        ensureRestored()
        return sessionState.value?.userId ?: error("Sync attempted while signed out")
    }

    private suspend fun requireAccessToken(): String {
        ensureRestored()
        val current = sessionState.value ?: error("Sync attempted while signed out")
        val expiresAt = current.expiresAtEpochMs ?: return current.accessToken
        if (clock.nowEpochMs() < expiresAt - REFRESH_LEEWAY_MS) return current.accessToken
        return renewSession(replacing = current.accessToken).accessToken
    }

    /**
     * A refresh that GoTrue *rejects* clears the session: the refresh token is
     * single-use and already invalidated, so every later attempt would fail the
     * same way, and dropping to signed-out puts the sign-in button back, which
     * is the only thing that can recover.
     *
     * A refresh that merely *fails* does not. A dropped connection, a timeout
     * or a 5xx says nothing about the token, and signing the user out for it
     * turned every stretch offline into a forced re-login — the more often
     * sync runs unattended, the more often that would have fired. The session
     * stays, the error propagates, and the next attempt tries again.
     *
     * [replacing] is the access token the caller found wanting. If the session
     * no longer holds it, another caller renewed it while this one waited on
     * the lock, and the result is reused rather than spending a second refresh
     * token. Keying that off the token rather than the expiry stamp is what
     * lets a *reactive* renewal happen at all: a 401 on a token with time left
     * (revoked early, a wrong device clock) or a token minted before a purchase
     * (ADR 0019) has a perfectly good expiry, and the stamp-based check this
     * replaced returned the same rejected token straight back.
     */
    private suspend fun renewSession(replacing: String): SyncSession = refreshMutex.withLock {
        ensureRestored()
        val current = sessionState.value ?: error("Sync attempted while signed out")
        if (current.accessToken != replacing) return@withLock current
        val refreshToken = current.refreshToken
        if (refreshToken == null) {
            clearSession()
            throw SyncSessionExpiredException()
        }
        val refreshed = try {
            auth.refreshSession(refreshToken).toSession()
        } catch (rejected: SupabaseHttpException) {
            // Anything else — a dropped connection, a timeout, a cancellation —
            // is not caught here and leaves the session alone.
            if (rejected.isAuthRejection()) {
                clearSession()
                throw SyncSessionExpiredException(rejected)
            }
            throw rejected
        }
        persist(refreshed)
        refreshed
    }

    private fun SupabaseHttpException.isAuthRejection(): Boolean = status == HTTP_BAD_REQUEST || status == HTTP_UNAUTHORIZED

    private suspend fun clearSession() {
        sessionState.value = null
        sessionStore.clear()
        restored = true
    }

    private suspend fun persist(session: SyncSession) {
        // Saved before it is published: a collector that restarts on new credentials (the entitlement
        // flow's mapLatest) may be the very caller renewing, and publishing first would cancel this
        // save, leaving the store with a refresh token the rotation already spent. Published even if
        // the save fails, so the running process keeps the live session.
        try {
            sessionStore.save(session)
        } finally {
            sessionState.value = session
            restored = true
        }
    }

    private fun GoTrueSessionDto.toSession(): SyncSession = SyncSession(
        backendId = SyncBackendId.SUPABASE,
        userId = user.id,
        email = user.email,
        accessToken = accessToken,
        refreshToken = refreshToken,
        expiresAtEpochMs = expiresInSeconds?.let { seconds -> clock.nowEpochMs() + seconds * MILLIS_PER_SECOND },
    )

    private companion object {
        const val TABLE_COLLECTION_ENTRY = "collection_entry"
        const val TABLE_EPISODE_PROGRESS = "episode_progress"
        const val TABLE_MEDIA_LIST = "media_list"
        const val TABLE_LIST_ENTRY = "list_entry"
        const val TABLE_TRIAGE_DECISION = "triage_decision"
        const val TABLE_TRIAGE_SNOOZE = "triage_snooze"
        const val TABLE_EPISODE_PLAY = "episode_play"
        const val TABLE_TASTE_PROFILE = "taste_profile"
        const val MILLIS_PER_SECOND = 1000L

        /** Refresh a minute early rather than at the stroke of expiry, so a request in flight cannot age out mid-round-trip. */
        const val REFRESH_LEEWAY_MS = 60_000L

        const val ACCOUNT_CHANGED_DURING_DELETION = "The signed-in account changed while its deletion was in progress"
    }
}

/**
 * Builds the real Supabase backend over a caller-supplied [client]. The class
 * itself stays `internal`; this exists so a test outside `:core:sync` (the
 * app-level automatic-sync suites in `:app:shared`) can run the *real* backend
 * over a `FakeSupabaseServer`'s `MockEngine` instead of a stub that never
 * serialises a request. Production wiring goes through `syncModule`.
 */
fun createSupabaseSyncBackend(
    client: HttpClient,
    baseUrl: String,
    anonKey: String,
    sessionStore: SyncSessionStore,
    clock: AppClock,
): SyncBackend = SupabaseSyncBackend(client, baseUrl, anonKey, sessionStore, clock)
