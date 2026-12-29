package com.codingpit.muviss.core.sync.supabase

import com.codingpit.muviss.core.common.AppClock
import com.codingpit.muviss.core.sync.CollectionEntryChange
import com.codingpit.muviss.core.sync.DisplayPreferencesChange
import com.codingpit.muviss.core.sync.EpisodePlayChange
import com.codingpit.muviss.core.sync.EpisodeProgressChange
import com.codingpit.muviss.core.sync.ListEntryChange
import com.codingpit.muviss.core.sync.MediaListChange
import com.codingpit.muviss.core.sync.MutedGenreChange
import com.codingpit.muviss.core.sync.MutedGenreChoiceChange
import com.codingpit.muviss.core.sync.OAuthProvider
import com.codingpit.muviss.core.sync.PULL_PAGE_ROWS
import com.codingpit.muviss.core.sync.PUSH_CHUNK_ROWS
import com.codingpit.muviss.core.sync.ServerEntitlement
import com.codingpit.muviss.core.sync.SyncAccountMovedException
import com.codingpit.muviss.core.sync.SyncBackend
import com.codingpit.muviss.core.sync.SyncBackendId
import com.codingpit.muviss.core.sync.SyncChangeSet
import com.codingpit.muviss.core.sync.SyncCursor
import com.codingpit.muviss.core.sync.SyncPage
import com.codingpit.muviss.core.sync.SyncSession
import com.codingpit.muviss.core.sync.SyncSessionExpiredException
import com.codingpit.muviss.core.sync.SyncSessionStore
import com.codingpit.muviss.core.sync.SyncTable
import com.codingpit.muviss.core.sync.SyncTableMissingException
import com.codingpit.muviss.core.sync.SyncWriteRefusedException
import com.codingpit.muviss.core.sync.TasteProfileItemChange
import com.codingpit.muviss.core.sync.TriageDecisionChange
import com.codingpit.muviss.core.sync.TriageSnoozeChange
import com.codingpit.muviss.core.sync.companion.CompanionBackend
import com.codingpit.muviss.core.sync.companion.SupabaseCompanionBackend
import com.codingpit.muviss.core.sync.newPkcePair
import io.ktor.client.HttpClient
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

    override suspend fun signInAnonymously(): Result<SyncSession> = runCatching {
        auth.signInAnonymously().toSession().also { persist(it) }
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
        persist(session)
        session
    }.onFailure { pendingVerifier = null }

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
    override suspend fun push(changes: SyncChangeSet): Result<Unit> = push(changes, account = null)

    override suspend fun pushAs(accountId: String, changes: SyncChangeSet): Result<Unit> = push(changes, account = accountId)

    /** [account] null sends with whatever session is stored, as [push] always has; otherwise only with that account's. */
    private suspend fun push(changes: SyncChangeSet, account: String?): Result<Unit> = runCatching {
        pushRows(TABLE_COLLECTION_ENTRY, changes.collectionEntries, CollectionEntryChange.serializer(), account)
        pushRows(TABLE_EPISODE_PROGRESS, changes.episodeProgress, EpisodeProgressChange.serializer(), account)
        pushRows(TABLE_MEDIA_LIST, changes.mediaLists, MediaListChange.serializer(), account)
        pushRows(TABLE_LIST_ENTRY, changes.listEntries, ListEntryChange.serializer(), account)
        pushRows(TABLE_TRIAGE_DECISION, changes.triageDecisions, TriageDecisionChange.serializer(), account)
        pushRows(TABLE_TRIAGE_SNOOZE, changes.triageSnoozes, TriageSnoozeChange.serializer(), account)
        pushRows(TABLE_EPISODE_PLAY, changes.episodePlays, EpisodePlayChange.serializer(), account)
        pushRows(TABLE_TASTE_PROFILE, changes.tasteProfileItems, TasteProfileItemChange.serializer(), account)
        // The marker before its decisions, parent first. Both are ordinary last-write-wins rows (ADR 0036, #644).
        // A project whose migrations stop before their tables defers them (SyncTableMissingException), as the pull reads them empty.
        deferUnlessPresent(SyncTable.MUTED_GENRE_CHOICE) { pushRows(TABLE_MUTED_GENRE_CHOICE, changes.mutedGenreChoices, MutedGenreChoiceChange.serializer(), account) }
        deferUnlessPresent(SyncTable.MUTED_GENRE) { pushRows(TABLE_MUTED_GENRE, changes.mutedGenres, MutedGenreChange.serializer(), account) }
        // Never an upsert: the group is written only over the copy it was merged with (pushDisplayPreferencesAs).
        require(changes.displayPreferences.isEmpty()) { "the Display Preferences group is sent only through pushDisplayPreferencesAs" }
    }

    /**
     * A compare-and-set on the group's one row (ADR 0036, #801): an `INSERT` when the account had no row
     * (a row created since is `23505`), otherwise a `PATCH` filtered on the `server_seq` the pre-read saw
     * ([expected] is that page's cursor, which for a one-row table is the row's own `server_seq`). Either
     * miss is false. The last-write-wins trigger still runs on the update, as for every table.
     */
    override suspend fun pushDisplayPreferencesAs(accountId: String, group: DisplayPreferencesChange, expected: SyncCursor?): Result<Boolean> = runCatching {
        try {
            withAccessTokenOf(accountId) { token ->
                if (expected == null) {
                    postgrest.insert(TABLE_DISPLAY_PREFERENCES, token, group, DisplayPreferencesChange.serializer())
                    true
                } else {
                    postgrest.updateIfUnchanged(TABLE_DISPLAY_PREFERENCES, token, expected.position, group, DisplayPreferencesChange.serializer())
                }
            }
        } catch (refused: SupabaseHttpException) {
            when {
                refused.postgrestCode == UNIQUE_VIOLATION -> false

                // A project whose migrations stop before this table's: nothing written, the group waits.
                refused.isMissingTable -> false

                refused.isRowLevelSecurityRefusal -> throw SyncWriteRefusedException(refused)

                else -> throw refused
            }
        }
    }

    /**
     * [block] for a table a project may not have yet: a missing table (`PGRST205`) fails with [SyncTableMissingException],
     * which the change-log reads as "these rows wait", never as sent. Any other failure propagates unchanged.
     */
    private suspend fun deferUnlessPresent(table: SyncTable, block: suspend () -> Unit) {
        try {
            block()
        } catch (missing: SupabaseHttpException) {
            if (!missing.isMissingTable) throw missing
            throw SyncTableMissingException(table, missing)
        }
    }

    /**
     * A row-level-security refusal is surfaced as [SyncWriteRefusedException]
     * rather than a plain HTTP failure: since ADR 0019 it is what the server
     * answers a push from a token without a live `sync_until` claim, which the
     * engine shows as the paywall. Whether this particular refusal *was* that
     * is the engine's to decide (see [SyncWriteRefusedException]).
     */
    private suspend fun <T> pushRows(table: String, rows: List<T>, serializer: KSerializer<T>, account: String?) {
        rows.chunked(PUSH_CHUNK_ROWS).forEach { chunk ->
            try {
                withAccessTokenOf(account) { token -> postgrest.upsert(table, token, chunk, serializer) }
            } catch (refused: SupabaseHttpException) {
                if (refused.isRowLevelSecurityRefusal) throw SyncWriteRefusedException(refused)
                throw refused
            }
        }
    }

    override suspend fun pull(after: Map<SyncTable, SyncCursor>, onPage: suspend (SyncPage) -> Unit): Result<Unit> = pull(after, SyncTable.entries.toSet(), onPage)

    override suspend fun pull(
        after: Map<SyncTable, SyncCursor>,
        tables: Set<SyncTable>,
        onPage: suspend (SyncPage) -> Unit,
    ): Result<Unit> = pull(after, tables, account = null, onPage)

    override suspend fun pullAs(
        accountId: String,
        after: Map<SyncTable, SyncCursor>,
        tables: Set<SyncTable>,
        onPage: suspend (SyncPage) -> Unit,
    ): Result<Unit> = pull(after, tables, account = accountId, onPage)

    private suspend fun pull(
        after: Map<SyncTable, SyncCursor>,
        tables: Set<SyncTable>,
        account: String?,
        onPage: suspend (SyncPage) -> Unit,
    ): Result<Unit> = runCatching {
        for (table in SyncTable.entries) {
            if (table !in tables) continue
            val start = after[table]?.position ?: 0L
            when (table) {
                SyncTable.COLLECTION_ENTRY -> drain(RemoteTable(table, TABLE_COLLECTION_ENTRY, CollectionEntryChange.serializer()) { SyncChangeSet(collectionEntries = it) }, start, account, onPage)

                SyncTable.EPISODE_PROGRESS -> drain(RemoteTable(table, TABLE_EPISODE_PROGRESS, EpisodeProgressChange.serializer()) { SyncChangeSet(episodeProgress = it) }, start, account, onPage)

                SyncTable.MEDIA_LIST -> drain(RemoteTable(table, TABLE_MEDIA_LIST, MediaListChange.serializer()) { SyncChangeSet(mediaLists = it) }, start, account, onPage)

                SyncTable.LIST_ENTRY -> drain(RemoteTable(table, TABLE_LIST_ENTRY, ListEntryChange.serializer()) { SyncChangeSet(listEntries = it) }, start, account, onPage)

                SyncTable.TRIAGE_DECISION -> drain(RemoteTable(table, TABLE_TRIAGE_DECISION, TriageDecisionChange.serializer()) { SyncChangeSet(triageDecisions = it) }, start, account, onPage)

                SyncTable.TRIAGE_SNOOZE -> drain(RemoteTable(table, TABLE_TRIAGE_SNOOZE, TriageSnoozeChange.serializer()) { SyncChangeSet(triageSnoozes = it) }, start, account, onPage)

                SyncTable.EPISODE_PLAY -> drain(RemoteTable(table, TABLE_EPISODE_PLAY, EpisodePlayChange.serializer()) { SyncChangeSet(episodePlays = it) }, start, account, onPage)

                SyncTable.TASTE_PROFILE -> drain(RemoteTable(table, TABLE_TASTE_PROFILE, TasteProfileItemChange.serializer()) { SyncChangeSet(tasteProfileItems = it) }, start, account, onPage)

                SyncTable.DISPLAY_PREFERENCES -> try {
                    drain(RemoteTable(table, TABLE_DISPLAY_PREFERENCES, DisplayPreferencesChange.serializer()) { SyncChangeSet(displayPreferences = it) }, start, account, onPage)
                } catch (missing: SupabaseHttpException) {
                    // A project without the table yet (its migration not applied) reads as an empty table: no page, so
                    // its cursor stays where it was, and the library's pull completes. Any other failure still fails
                    // the pull, which moves no cursor (#801).
                    if (!missing.isMissingTable) throw missing
                }

                SyncTable.MUTED_GENRE_CHOICE -> drainUnlessMissing(RemoteTable(table, TABLE_MUTED_GENRE_CHOICE, MutedGenreChoiceChange.serializer()) { SyncChangeSet(mutedGenreChoices = it) }, start, account, onPage)

                SyncTable.MUTED_GENRE -> drainUnlessMissing(RemoteTable(table, TABLE_MUTED_GENRE, MutedGenreChange.serializer()) { SyncChangeSet(mutedGenres = it) }, start, account, onPage)
            }
        }
    }

    /** The token's `sync_until` claim (ADR 0019); see [syncUntilClaimEpochMs] for why reading it unverified is enough. */
    override suspend fun syncGrantedUntil(): Long? {
        ensureRestored()
        val current = sessionState.value ?: return null
        // A token past its expiry grants nothing, whatever its claim: the server rejects it before
        // reading the claim, and its renewal may carry none. Only actual expiry counts here, not the
        // renewal leeway: a token close to expiry is still honoured (the check after a pull relies on
        // that), and renewing early before a discard or merge is the engine's job.
        val expiresAt = current.expiresAtEpochMs
        if (expiresAt != null && clock.nowEpochMs() >= expiresAt) return null
        return syncUntilClaimEpochMs(current.accessToken)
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
    override suspend fun deleteAccount(accountId: String): Result<Unit> = runCatching {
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
        // The server has deleted the account: a cancellation from here on must not turn that into a
        // failure, or the engine skips erasing the library and recording its owner.
        withContext(NonCancellable) { withRefreshLockToClear { if (sessionState.value?.userId == account) clearSession() } }
    }

    /** One synced table as this backend addresses it: its seam name, its PostgREST name, and how its rows decode and wrap into a [SyncChangeSet]. */
    private class RemoteTable<T>(
        val table: SyncTable,
        val remoteName: String,
        val serializer: KSerializer<T>,
        val wrap: (List<T>) -> SyncChangeSet,
    )

    /**
     * [drain] for a table a project may not have yet (its migration not applied): that reads as an empty table,
     * as the Display Preferences pull does, so the library's pull still completes and the cursor stays put.
     */
    private suspend fun <T> drainUnlessMissing(remote: RemoteTable<T>, start: Long, account: String?, onPage: suspend (SyncPage) -> Unit) {
        try {
            drain(remote, start, account, onPage)
        } catch (missing: SupabaseHttpException) {
            if (!missing.isMissingTable) throw missing
        }
    }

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
    private suspend fun <T> drain(remote: RemoteTable<T>, start: Long, account: String?, onPage: suspend (SyncPage) -> Unit) {
        var position = start
        while (true) {
            val rows = withAccessTokenOf(account) { token -> postgrest.selectPage(remote.remoteName, token, position, PULL_PAGE_ROWS, remote.serializer) }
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

    /**
     * [withAccessToken] bound to [account] when it is not null: the token is used only while the session
     * holding it is that account's, and a 401 retry only with a renewal that is still that account's. A
     * sign-in landing between the engine's check and a request, or during a renewal, fails the request with
     * [SyncAccountMovedException] rather than sending this device's rows with the other account's token,
     * as [deleteAccount] already refuses to.
     */
    private suspend fun <T> withAccessTokenOf(account: String?, block: suspend (String) -> T): T {
        if (account == null) return withAccessToken(block)
        // One session value gives both the account and the token, so the token sent is always the one whose account
        // was checked. A renewal for the same account landing meanwhile is not an account change: this token was
        // issued to that account too, and a 401 on it renews below (#801).
        val session = requireSession()
        requireHeldBy(account, session.userId)
        val token = session.accessToken
        return try {
            block(token)
        } catch (e: SupabaseHttpException) {
            if (e.status != HTTP_UNAUTHORIZED) throw e
            val renewed = renewSession(replacing = token)
            requireHeldBy(account, renewed.userId)
            block(renewed.accessToken)
        }
    }

    private fun requireHeldBy(account: String, holder: String?) {
        if (holder != account) throw SyncAccountMovedException(account, holder ?: sessionState.value?.userId)
    }

    private suspend fun requireAccessToken(): String = requireSession().accessToken

    /** The stored session, renewed first when its token is about to expire. */
    private suspend fun requireSession(): SyncSession {
        ensureRestored()
        val current = sessionState.value ?: error("Sync attempted while signed out")
        val expiresAt = current.expiresAtEpochMs ?: return current
        if (clock.nowEpochMs() < expiresAt - REFRESH_LEEWAY_MS) return current
        return renewSession(replacing = current.accessToken)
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
        const val TABLE_DISPLAY_PREFERENCES = "display_preferences"
        const val TABLE_MUTED_GENRE_CHOICE = "muted_genre_choice"
        const val TABLE_MUTED_GENRE = "muted_genre"

        /** SQLSTATE `unique_violation`: an insert found the row already there. */
        const val UNIQUE_VIOLATION = "23505"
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
