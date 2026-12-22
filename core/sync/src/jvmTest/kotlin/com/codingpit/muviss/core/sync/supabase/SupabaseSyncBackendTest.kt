package com.codingpit.muviss.core.sync.supabase

import com.codingpit.muviss.core.common.AppClock
import com.codingpit.muviss.core.sync.CollectionEntryChange
import com.codingpit.muviss.core.sync.OAuthProvider
import com.codingpit.muviss.core.sync.ServerEntitlement
import com.codingpit.muviss.core.sync.SyncAccountChangedException
import com.codingpit.muviss.core.sync.SyncBackendId
import com.codingpit.muviss.core.sync.SyncChangeSet
import com.codingpit.muviss.core.sync.SyncDeletionCleanupException
import com.codingpit.muviss.core.sync.SyncFailureReason
import com.codingpit.muviss.core.sync.SyncSession
import com.codingpit.muviss.core.sync.SyncSessionExpiredException
import com.codingpit.muviss.core.sync.SyncSessionStore
import com.codingpit.muviss.core.sync.SyncWriteRefusedException
import com.codingpit.muviss.core.sync.companion.CompanionChangeSet
import com.codingpit.muviss.core.sync.companion.CompanionLinkChange
import com.codingpit.muviss.core.sync.companion.CompanionPoolEntryChange
import com.codingpit.muviss.core.testing.FakeClock
import com.codingpit.muviss.core.testing.FakeSupabaseServer
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The first tests this class has ever had. `SupabaseSyncBackend` shipped with
 * ADR 0009 verified against nothing but the fake backend one layer above it,
 * which is exactly the layer that could not see any of what is checked here —
 * a Supabase response's HTTP status, and whether an expired token is ever
 * renewed. Both were broken; see ADR 0018.
 */
// One class on purpose: every case shares this file's MockEngine fixtures, which a split would copy.
@Suppress("LargeClass")
class SupabaseSyncBackendTest {

    private class InMemorySessionStore(private var session: SyncSession? = null) : SyncSessionStore {
        var cleared = false
        override suspend fun load(): SyncSession? = session
        override suspend fun save(session: SyncSession) {
            this.session = session
        }

        override suspend fun clear() {
            session = null
            cleared = true
        }
    }

    /** A store whose clear fails, as a full or locked disk does after the server has confirmed a deletion. */
    private class ClearFailingSessionStore(private var session: SyncSession? = null) : SyncSessionStore {
        override suspend fun load(): SyncSession? = session
        override suspend fun save(session: SyncSession) {
            this.session = session
        }

        override suspend fun clear() {
            error("disk full")
        }
    }

    private val json = Json { ignoreUnknownKeys = true }

    private fun sessionExpiringAt(expiresAtEpochMs: Long?, refreshToken: String? = "refresh-1") = SyncSession(
        backendId = SyncBackendId.SUPABASE,
        userId = "user-1",
        email = "person@example.com",
        accessToken = "expired-token",
        refreshToken = refreshToken,
        expiresAtEpochMs = expiresAtEpochMs,
    )

    private fun backend(
        store: SyncSessionStore,
        clock: AppClock,
        handler: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData,
    ): Pair<SupabaseSyncBackend, MutableList<HttpRequestData>> {
        val requests = mutableListOf<HttpRequestData>()
        val engine = MockEngine { request ->
            requests += request
            handler(request)
        }
        val client = HttpClient(engine) {
            install(ContentNegotiation) { json(json) }
        }
        return SupabaseSyncBackend(
            client = client,
            baseUrl = BASE_URL,
            anonKey = "anon-key",
            sessionStore = store,
            clock = clock,
        ) to requests
    }

    private fun MockRequestHandleScope.jsonOk(body: String) = respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))

    private val sessionBody = """
        {"access_token":"fresh-token","refresh_token":"refresh-2","expires_in":3600,
         "user":{"id":"user-1","email":"person@example.com"}}
    """.trimIndent()

    private val otherAccountBody = sessionBody.replace("user-1", "user-2").replace("fresh-token", "b-token")

    private val companionChanges = CompanionChangeSet(
        links = listOf(
            CompanionLinkChange(
                userId = "user-1",
                recipientId = "user-2",
                state = "INVITED",
                nonce = "nonce",
                createdAtEpochMs = 1L,
                updatedAtEpochMs = 2L,
                deleted = false,
            ),
        ),
        poolEntries = listOf(
            CompanionPoolEntryChange(
                userId = "user-1",
                recipientId = "user-2",
                mediaId = "tmdb:movie:603",
                mediaType = "MOVIE",
                title = "The Matrix",
                posterUrl = null,
                genres = "",
                runtimeMinutes = null,
                started = false,
                seen = false,
                pinned = false,
                updatedAtEpochMs = 2L,
                deleted = false,
            ),
        ),
    )

    private val oneDirtyEntry = SyncChangeSet(
        collectionEntries = listOf(
            CollectionEntryChange(
                mediaId = "tmdb:movie:603",
                mediaType = "MOVIE",
                title = "The Matrix",
                posterUrl = null,
                releaseYear = 1999,
                productionStatus = "RELEASED",
                totalEpisodes = 0,
                airedEpisodes = 0,
                favorite = false,
                genres = "",
                runtimeMinutes = null,
                addedAtEpochMs = 1L,
                updatedAtEpochMs = 2L,
                deleted = false,
                rating = null,
                note = null,
            ),
        ),
    )

    // --- HTTP status handling (A1) ---------------------------------------

    @Test
    fun a_rejected_push_fails_instead_of_reporting_success() = runTest {
        // The bug this pins down: upsert() returns Unit and Ktor's
        // expectSuccess is off for the shared client, so a 401 used to look
        // exactly like a 200. SyncEngine would then clear isDirty on rows the
        // server never accepted and never retry them.
        val (backend, _) = backend(InMemorySessionStore(sessionExpiringAt(null)), FakeClock(1_000L)) {
            respond("""{"message":"JWT expired"}""", HttpStatusCode.Unauthorized, headersOf(HttpHeaders.ContentType, "application/json"))
        }

        val result = backend.push(oneDirtyEntry)

        assertTrue(result.isFailure, "a 401 push must not be reported as a successful one")
        assertTrue(
            result.exceptionOrNull()?.message.orEmpty().contains("401"),
            "the failure has to name the status, or the profile screen shows a message nobody can act on",
        )
    }

    @Test
    fun a_rejected_pull_fails_with_the_status_not_a_deserialization_error() = runTest {
        // PostgREST answers errors with a JSON object; decoding it as List<T>
        // would blow up complaining about the shape, never mentioning the 403.
        val (backend, _) = backend(InMemorySessionStore(sessionExpiringAt(null)), FakeClock(1_000L)) {
            respond("""{"message":"permission denied"}""", HttpStatusCode.Forbidden, headersOf(HttpHeaders.ContentType, "application/json"))
        }

        val result = backend.pull(emptyMap()) { }

        assertTrue(result.isFailure)
        val message = result.exceptionOrNull()?.message.orEmpty()
        assertTrue(message.contains("403"), "expected the status in: $message")
        assertTrue(message.contains("permission denied"), "expected the server's own words in: $message")
    }

    @Test
    fun a_successful_push_succeeds() = runTest {
        val (backend, requests) = backend(InMemorySessionStore(sessionExpiringAt(null)), FakeClock(1_000L)) {
            respond("", HttpStatusCode.Created)
        }

        assertTrue(backend.push(oneDirtyEntry).isSuccess)
        assertEquals(1, requests.size, "only the one non-empty table should be posted")
    }

    // --- Token refresh (A2) ----------------------------------------------

    @Test
    fun an_expiring_token_is_refreshed_before_the_request_that_would_have_failed() = runTest {
        // Without this, a session signed in on Monday stops syncing about an
        // hour later and only a manual re-login brings it back.
        val store = InMemorySessionStore(sessionExpiringAt(expiresAtEpochMs = 1_000L))
        val clock = FakeClock(1_000L)
        val (backend, requests) = backend(store, clock) { request ->
            if (request.url.encodedPath.endsWith("/auth/v1/token")) jsonOk(sessionBody) else respond("", HttpStatusCode.Created)
        }

        assertTrue(backend.push(oneDirtyEntry).isSuccess)

        assertEquals("/auth/v1/token", requests.first().url.encodedPath)
        assertEquals("refresh_token", requests.first().url.parameters["grant_type"])
        assertEquals("fresh-token", backend.session.first()?.accessToken)
        assertEquals("refresh-2", backend.session.first()?.refreshToken, "GoTrue rotates the refresh token; the new one has to be the one kept")
        assertEquals(1_000L + 3_600_000L, backend.session.first()?.expiresAtEpochMs)
    }

    @Test
    fun a_sign_out_during_a_refresh_is_not_undone_when_the_refresh_lands() = runTest {
        // Delete all data signs out (#645): a refresh already in flight must not save its new
        // session afterwards and leave the device signed in.
        val store = InMemorySessionStore(sessionExpiringAt(expiresAtEpochMs = 1_000L))
        val refreshing = CompletableDeferred<Unit>()
        val answer = CompletableDeferred<Unit>()
        val (backend, _) = backend(store, FakeClock(1_000L)) { request ->
            when {
                request.url.encodedPath.endsWith("/auth/v1/token") -> {
                    refreshing.complete(Unit)
                    answer.await()
                    jsonOk(sessionBody)
                }

                else -> respond("", HttpStatusCode.NoContent)
            }
        }

        val atClear = CompletableDeferred<Unit>()
        backend.onClearWaitingForRefresh = { atClear.complete(Unit) }
        val push = launch { backend.push(oneDirtyEntry) }
        refreshing.await()
        val signOut = launch(Dispatchers.Default) { backend.signOut() }
        // Checkpoint, not elapsed time: the sign-out is waiting for the renewal's lock (without the lock it
        // never fires and this test hangs until it fails, instead of passing by luck).
        atClear.await()
        answer.complete(Unit)
        push.join()
        signOut.join()

        assertNull(backend.session.first(), "the refreshed session landed before the sign-out, which then ended it")
        assertNull(store.load(), "and nothing was saved after the sign-out cleared the store")
    }

    @Test
    fun a_token_with_time_left_is_used_as_is() = runTest {
        val store = InMemorySessionStore(sessionExpiringAt(expiresAtEpochMs = 10_000_000L))
        val (backend, requests) = backend(store, FakeClock(1_000L)) { respond("", HttpStatusCode.Created) }

        backend.push(oneDirtyEntry)

        assertTrue(requests.none { it.url.encodedPath.endsWith("/auth/v1/token") }, "refreshing a live token is a wasted round trip on every sync")
    }

    @Test
    fun a_401_triggers_one_refresh_and_a_retry() = runTest {
        // Covers what the expiry stamp cannot predict: a wrong device clock, or
        // a token revoked server-side ahead of time.
        val store = InMemorySessionStore(sessionExpiringAt(expiresAtEpochMs = 10_000_000L))
        var pushAttempts = 0
        val (backend, _) = backend(store, FakeClock(1_000L)) { request ->
            when {
                request.url.encodedPath.endsWith("/auth/v1/token") -> jsonOk(sessionBody)

                else -> {
                    pushAttempts++
                    if (pushAttempts == 1) respond("""{"message":"JWT expired"}""", HttpStatusCode.Unauthorized) else respond("", HttpStatusCode.Created)
                }
            }
        }

        assertTrue(backend.push(oneDirtyEntry).isSuccess, "the retry after refreshing should carry the request through")
        assertEquals(2, pushAttempts)
    }

    @Test
    fun a_401_on_a_token_with_time_left_really_renews_it() = runTest {
        // The renewal used to re-check the expiry stamp under its lock, find
        // time left, and hand the rejected token straight back — so the retry
        // after a 401 on an early-revoked token was the same request again.
        val store = InMemorySessionStore(sessionExpiringAt(expiresAtEpochMs = 10_000_000L))
        val (backend, requests) = backend(store, FakeClock(1_000L)) { request ->
            when {
                request.url.encodedPath.endsWith("/auth/v1/token") -> jsonOk(sessionBody)
                request.headers[HttpHeaders.Authorization] == "Bearer expired-token" -> respond("""{"message":"JWT expired"}""", HttpStatusCode.Unauthorized)
                else -> respond("", HttpStatusCode.Created)
            }
        }

        assertTrue(backend.push(oneDirtyEntry).isSuccess)
        assertEquals("Bearer fresh-token", requests.last().headers[HttpHeaders.Authorization])
        assertEquals(1, requests.count { it.url.encodedPath.endsWith("/auth/v1/token") })
    }

    // --- The paid gate (ADR 0019) -------------------------------------------

    @Test
    fun a_push_refused_by_row_level_security_is_a_write_refusal() = runTest {
        val (backend, _) = backend(InMemorySessionStore(sessionExpiringAt(null)), FakeClock(1_000L)) {
            respond(
                """{"code":"42501","details":null,"hint":null,"message":"new row violates row-level security policy for table \"collection_entry\""}""",
                HttpStatusCode.Forbidden,
                headersOf(HttpHeaders.ContentType, "application/json"),
            )
        }

        val failure = backend.push(oneDirtyEntry).exceptionOrNull()

        assertIs<SyncWriteRefusedException>(failure)
        assertEquals(SyncFailureReason.Unauthorised, SyncFailureReason.classify(failure), "when it is not the paywall it still reads as a refusal")
    }

    @Test
    fun a_403_without_the_rls_code_is_an_ordinary_failure() = runTest {
        val (backend, _) = backend(InMemorySessionStore(sessionExpiringAt(null)), FakeClock(1_000L)) {
            respond("""{"message":"forbidden by a proxy"}""", HttpStatusCode.Forbidden)
        }

        assertIs<SupabaseHttpException>(backend.push(oneDirtyEntry).exceptionOrNull())
    }

    @Test
    fun the_grant_is_read_from_the_tokens_sync_until_claim() = runTest {
        val withClaim = sessionExpiringAt(null).copy(accessToken = FakeSupabaseServer.accessToken("user-1", syncUntil = "2026-11-09T00:16:15Z"))
        val (backend, requests) = backend(InMemorySessionStore(withClaim), FakeClock(1_000L)) { respond("", HttpStatusCode.Created) }

        assertEquals(1_794_183_375_000L, backend.syncGrantedUntil())
        assertTrue(requests.isEmpty(), "the fast path never touches the network")
    }

    @Test
    fun an_expired_token_grants_nothing_whatever_its_claim_says() = runTest {
        // The server rejects the token before it reads the claim, and its renewal may carry none:
        // counting it as a grant let a discard or merge run before the first request renewed it.
        val expired = sessionExpiringAt(expiresAtEpochMs = 1_000L)
            .copy(accessToken = FakeSupabaseServer.accessToken("user-1", syncUntil = "2026-11-09T00:16:15Z"))
        val (backend, requests) = backend(InMemorySessionStore(expired), FakeClock(2_000L)) { respond("", HttpStatusCode.Created) }

        assertNull(backend.syncGrantedUntil())
        assertTrue(requests.isEmpty())
    }

    @Test
    fun a_token_inside_its_renewal_leeway_still_grants_what_its_claim_says() = runTest {
        // Renewing early is for requests; a token that has not expired is still one the server honours,
        // so the check after a pull must not read the leeway as a lost grant.
        val closeToExpiry = sessionExpiringAt(expiresAtEpochMs = 120_000L)
            .copy(accessToken = FakeSupabaseServer.accessToken("user-1", syncUntil = "2026-11-09T00:16:15Z"))
        val (backend, requests) = backend(InMemorySessionStore(closeToExpiry), FakeClock(61_000L)) { respond("", HttpStatusCode.Created) }

        assertEquals(1_794_183_375_000L, backend.syncGrantedUntil())
        assertTrue(requests.isEmpty())
    }

    @Test
    fun a_token_without_the_claim_grants_nothing_and_signed_out_neither() = runTest {
        val (backend, _) = backend(InMemorySessionStore(sessionExpiringAt(null)), FakeClock(1_000L)) { respond("", HttpStatusCode.Created) }
        assertNull(backend.syncGrantedUntil(), "expired-token is not even a JWT")

        val (signedOut, _) = backend(InMemorySessionStore(), FakeClock(1_000L)) { respond("", HttpStatusCode.Created) }
        assertNull(signedOut.syncGrantedUntil())
    }

    @Test
    fun the_entitlement_row_is_read_with_postgrests_timestamp_format() = runTest {
        val (backend, requests) = backend(InMemorySessionStore(sessionExpiringAt(null)), FakeClock(1_000L)) {
            jsonOk("""[{"active":true,"expires_at":"2026-11-09T00:16:15.289+00:00"}]""")
        }

        assertEquals(ServerEntitlement(active = true, expiresAtEpochMs = 1_794_183_375_289L), backend.fetchEntitlement().getOrThrow())
        assertEquals("/rest/v1/entitlement", requests.single().url.encodedPath)
        assertEquals("Bearer expired-token", requests.single().headers[HttpHeaders.Authorization])
    }

    @Test
    fun no_entitlement_row_is_no_entitlement() = runTest {
        val (backend, _) = backend(InMemorySessionStore(sessionExpiringAt(null)), FakeClock(1_000L)) { jsonOk("[]") }

        assertNull(backend.fetchEntitlement().getOrThrow())
    }

    @Test
    fun refreshing_on_demand_renews_a_token_that_has_time_left() = runTest {
        val store = InMemorySessionStore(sessionExpiringAt(expiresAtEpochMs = 10_000_000L))
        val (backend, _) = backend(store, FakeClock(1_000L)) { jsonOk(sessionBody) }

        assertEquals("fresh-token", backend.refreshSession().getOrThrow().accessToken)
        assertEquals("fresh-token", backend.session.first()?.accessToken)
    }

    @Test
    fun deleting_the_account_calls_the_function_with_the_callers_token_and_signs_out_locally() = runTest {
        val store = InMemorySessionStore(sessionExpiringAt(null))
        val (backend, requests) = backend(store, FakeClock(1_000L)) { jsonOk("""{"deleted":"user-1"}""") }

        assertTrue(backend.deleteAccount("user-1").isSuccess)

        val request = requests.single()
        assertEquals("/functions/v1/delete-account", request.url.encodedPath)
        assertEquals("POST", request.method.value)
        assertEquals("Bearer expired-token", request.headers[HttpHeaders.Authorization])
        assertEquals("anon-key", request.headers["apikey"])
        assertNull(backend.session.first())
        assertTrue(store.cleared)
    }

    @Test
    fun a_refresh_in_flight_cannot_restore_the_session_of_a_deleted_account() = runTest {
        // The same race as the sign-out one above (#645): a renewal that lands after the
        // deletion cleared the session would save the deleted account's credentials again.
        val store = InMemorySessionStore(sessionExpiringAt(expiresAtEpochMs = null))
        val refreshing = CompletableDeferred<Unit>()
        val answer = CompletableDeferred<Unit>()
        val atClear = CompletableDeferred<Unit>()
        val (backend, _) = backend(store, FakeClock(1_000L)) { request ->
            when {
                request.url.encodedPath.endsWith("/auth/v1/token") -> {
                    refreshing.complete(Unit)
                    answer.await()
                    jsonOk(sessionBody)
                }

                else -> jsonOk("""{"deleted":"user-1"}""")
            }
        }

        backend.onClearWaitingForRefresh = { atClear.complete(Unit) }
        val refresh = launch { backend.refreshSession() }
        refreshing.await()
        val deletion = async(Dispatchers.Default) { backend.deleteAccount("user-1") }
        // Checkpoint, not elapsed time: the server confirmed and the clear is waiting for the renewal's lock.
        // Without the lock it never fires: the clear would run now and the renewal would save the account again.
        atClear.await()
        assertTrue(deletion.isActive, "the clear waits for the renewal in flight")
        answer.complete(Unit)
        refresh.join()

        assertTrue(deletion.await().isSuccess)
        assertNull(backend.session.first(), "the renewal landed first, and the deletion then ended the session")
        assertNull(store.load(), "nothing was saved after the deletion cleared the store")
    }

    @Test
    fun a_deletion_the_server_confirmed_still_reports_it_when_cancelled_while_waiting_to_clear() = runTest {
        // Once the server has deleted the account, the caller must hear so: the engine erases the
        // library and records its owner only on success, and a cancellation read as a failure skipped both.
        val store = InMemorySessionStore(sessionExpiringAt(expiresAtEpochMs = null))
        val refreshing = CompletableDeferred<Unit>()
        val answer = CompletableDeferred<Unit>()
        val atClear = CompletableDeferred<Unit>()
        val (backend, _) = backend(store, FakeClock(1_000L)) { request ->
            when {
                request.url.encodedPath.endsWith("/auth/v1/token") -> {
                    refreshing.complete(Unit)
                    answer.await()
                    jsonOk(sessionBody)
                }

                else -> jsonOk("""{"deleted":"user-1"}""")
            }
        }

        backend.onClearWaitingForRefresh = { atClear.complete(Unit) }
        val refresh = launch { backend.refreshSession() }
        refreshing.await()
        val reported = CompletableDeferred<Result<Unit>>()
        val deletion = launch(Dispatchers.Default) { reported.complete(backend.deleteAccount("user-1")) }
        // Cancelled while the clear waits for the renewal's lock, after the server confirmed: not during the request.
        atClear.await()
        deletion.cancel()
        answer.complete(Unit)
        refresh.join()
        deletion.join()

        assertTrue(reported.isCompleted && reported.await().isSuccess, "the server deleted the account")
        assertNull(backend.session.first())
        assertNull(store.load())
    }

    @Test
    fun a_deletion_never_sends_the_token_of_an_account_that_signed_in_after_it_was_asked_for() = runTest {
        // The engine checks the account before it calls in; a sign-in can still land in between,
        // and the first request would carry that other account's token.
        val other = sessionExpiringAt(null).copy(userId = "user-2", accessToken = "other-token")
        val (backend, requests) = backend(InMemorySessionStore(other), FakeClock(1_000L)) { respond("", HttpStatusCode.OK) }

        assertEquals("user-2", assertIs<SyncAccountChangedException>(backend.deleteAccount("user-1").exceptionOrNull()).currentAccountId)

        assertTrue(requests.none { it.url.encodedPath == "/functions/v1/delete-account" }, "nothing was sent for the other account")
        assertEquals("user-2", backend.session.first()?.userId, "the account that signed in stays signed in")
    }

    @Test
    fun a_deletion_retried_after_a_401_never_carries_another_accounts_token() = runTest {
        // Another account signs in while the first request is out, then that request is a 401:
        // the retry would otherwise renew to the session now stored, and delete the other account.
        val store = InMemorySessionStore(sessionExpiringAt(null))
        lateinit var backend: SupabaseSyncBackend
        val (created, requests) = backend(store, FakeClock(1_000L)) { request ->
            when {
                request.url.encodedPath.endsWith("/auth/v1/token") -> jsonOk(
                    """{"access_token":"other-token","refresh_token":"other-refresh","expires_in":3600,"user":{"id":"user-2","email":"other@example.com"}}""",
                )

                else -> {
                    backend.beginOAuth(OAuthProvider.GITHUB, REDIRECT)
                    backend.completeOAuth("auth-code").getOrThrow()
                    respond("""{"error":"unauthorized"}""", HttpStatusCode.Unauthorized)
                }
            }
        }
        backend = created

        assertEquals("user-2", assertIs<SyncAccountChangedException>(backend.deleteAccount("user-1").exceptionOrNull()).currentAccountId)

        val deletions = requests.filter { it.url.encodedPath == "/functions/v1/delete-account" }
        assertEquals(listOf("Bearer expired-token"), deletions.map { it.headers[HttpHeaders.Authorization] })
        assertEquals("user-2", backend.session.first()?.userId, "the account that signed in stays signed in")
    }

    @Test
    fun a_renewal_cancelled_by_its_own_new_credentials_still_saves_the_rotated_refresh_token() = runTest {
        // The entitlement flow restarts its read on every new credentials value (mapLatest), and
        // that read may be the one renewing: publishing first cancelled the save it was still in.
        val saved = mutableListOf<SyncSession>()
        val store = object : SyncSessionStore {
            override suspend fun load(): SyncSession? = sessionExpiringAt(null)
            override suspend fun save(session: SyncSession) {
                delay(10)
                saved += session
            }

            override suspend fun clear() = Unit
        }
        val (backend, _) = backend(store, FakeClock(1_000L)) { jsonOk(sessionBody) }
        backend.session.first()
        val renewal = launch { backend.refreshSession() }
        val watcher = launch {
            backend.session.first { it?.accessToken == "fresh-token" }
            renewal.cancel()
        }

        renewal.join()
        watcher.cancel()

        assertEquals(listOf("refresh-2"), saved.map { it.refreshToken }, "the rotated token reached the store")
    }

    @Test
    fun a_sign_in_that_lands_after_a_401_is_never_sent_the_cycles_request_under_the_new_account() = runTest {
        // #1419: the 401 path of withAccessTokenOf. The cycle is for user-1; its upsert is refused, and user-2
        // signs in before the renewal runs. The renewal then finds user-2 stored, must not use it, and must not
        // send a request with its token.
        val store = InMemorySessionStore(sessionExpiringAt(expiresAtEpochMs = null))
        val refused = CompletableDeferred<Unit>()
        val signedIn = CompletableDeferred<Unit>()
        val otherAccount = sessionBody.replace("user-1", "user-2").replace("fresh-token", "b-token")
        val (backend, requests) = backend(store, FakeClock(1_000L)) { request ->
            when {
                request.url.encodedPath.endsWith("/auth/v1/signup") -> jsonOk(otherAccount)

                request.url.encodedPath.endsWith("/auth/v1/token") -> error("a renewal for the cycle's account must not run once another account is stored")

                request.url.encodedPath.contains("/rest/v1/") -> {
                    refused.complete(Unit)
                    signedIn.await()
                    respond("", HttpStatusCode.Unauthorized)
                }

                else -> respond("", HttpStatusCode.NoContent)
            }
        }

        val push = async(Dispatchers.Default) { backend.push(oneDirtyEntry, "user-1") }
        refused.await()
        backend.signInAnonymously().getOrThrow()
        signedIn.complete(Unit)
        val result = push.await()

        assertIs<SyncAccountChangedException>(result.exceptionOrNull(), "the cycle answers for the account it started for")
        assertTrue(
            requests.none { it.headers[HttpHeaders.Authorization]?.contains("b-token") == true },
            "no request for the cycle carried the account that signed in meanwhile",
        )
    }

    @Test
    fun a_companion_push_that_meets_a_sign_in_sends_nothing_under_the_new_account() = runTest {
        // #1415: co-watch's push is pinned like the cycle's. Its link rows are refused, and the account that
        // signed in meanwhile must get no request, including the pool rows that would follow.
        val store = InMemorySessionStore(sessionExpiringAt(expiresAtEpochMs = null))
        val refused = CompletableDeferred<Unit>()
        val signedIn = CompletableDeferred<Unit>()
        val (backend, requests) = backend(store, FakeClock(1_000L)) { request ->
            when {
                request.url.encodedPath.endsWith("/auth/v1/signup") -> jsonOk(otherAccountBody)

                request.url.encodedPath.endsWith("/auth/v1/token") -> error("a renewal must not run for another account")

                request.url.encodedPath.contains("/rest/v1/cowatch_link") -> {
                    refused.complete(Unit)
                    signedIn.await()
                    respond("", HttpStatusCode.Unauthorized)
                }

                else -> respond("", HttpStatusCode.Created)
            }
        }

        val push = async(Dispatchers.Default) { backend.companionBackend().push(companionChanges, accountId = "user-1") }
        refused.await()
        backend.signInAnonymously().getOrThrow()
        signedIn.complete(Unit)

        assertIs<SyncAccountChangedException>(push.await().exceptionOrNull())
        assertTrue(requests.none { it.headers[HttpHeaders.Authorization]?.contains("b-token") == true }, "no co-watch request carried the new account's token")
        assertTrue(requests.none { it.url.encodedPath.contains("/rest/v1/cowatch_pool_entry") }, "the pool rows were not sent after the account changed")
    }

    @Test
    fun a_companion_pull_that_meets_a_sign_in_reads_nothing_under_the_new_account() = runTest {
        val store = InMemorySessionStore(sessionExpiringAt(expiresAtEpochMs = null))
        val refused = CompletableDeferred<Unit>()
        val signedIn = CompletableDeferred<Unit>()
        val (backend, requests) = backend(store, FakeClock(1_000L)) { request ->
            when {
                request.url.encodedPath.endsWith("/auth/v1/signup") -> jsonOk(otherAccountBody)

                request.url.encodedPath.endsWith("/auth/v1/token") -> error("a renewal must not run for another account")

                request.url.encodedPath.contains("/rest/v1/cowatch_link") -> {
                    refused.complete(Unit)
                    signedIn.await()
                    respond("", HttpStatusCode.Unauthorized)
                }

                else -> respond("[]", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
            }
        }

        val pull = async(Dispatchers.Default) { backend.companionBackend().pull(emptyMap(), accountId = "user-1") { } }
        refused.await()
        backend.signInAnonymously().getOrThrow()
        signedIn.complete(Unit)

        assertIs<SyncAccountChangedException>(pull.await().exceptionOrNull())
        assertTrue(requests.none { it.headers[HttpHeaders.Authorization]?.contains("b-token") == true }, "no co-watch read carried the new account's token")
    }

    @Test
    fun the_grant_and_the_entitlement_are_read_only_for_the_account_asked_about() = runTest {
        val withClaim = sessionExpiringAt(null).copy(accessToken = FakeSupabaseServer.accessToken("user-1", syncUntil = "2026-11-09T00:16:15Z"))
        val (backend, requests) = backend(InMemorySessionStore(withClaim), FakeClock(1_000L)) { respond("[]", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json")) }

        assertEquals(1_794_183_375_000L, backend.syncGrantedUntil("user-1"))
        assertNull(backend.syncGrantedUntil("user-2"), "another account's grant is not this account's to judge")
        assertIs<SyncAccountChangedException>(backend.fetchEntitlement("user-2").exceptionOrNull())
        assertTrue(requests.isEmpty(), "and the entitlement of another account is not requested")
    }

    @Test
    fun a_sign_in_during_a_renewal_is_not_undone_when_the_renewal_lands() = runTest {
        // #1416 / #1360: account A's refresh is on the wire when B signs in. Saved without the refresh
        // lock, B's session would be overwritten by A's refreshed one when the refresh lands.
        val store = InMemorySessionStore(sessionExpiringAt(expiresAtEpochMs = 1_000L))
        val refreshing = CompletableDeferred<Unit>()
        val answer = CompletableDeferred<Unit>()
        val otherAccount = sessionBody.replace("user-1", "user-2")
        val (backend, _) = backend(store, FakeClock(1_000L)) { request ->
            when {
                request.url.encodedPath.endsWith("/auth/v1/token") -> {
                    refreshing.complete(Unit)
                    answer.await()
                    jsonOk(sessionBody)
                }

                request.url.encodedPath.endsWith("/auth/v1/signup") -> jsonOk(otherAccount)

                else -> respond("", HttpStatusCode.NoContent)
            }
        }

        val push = launch(Dispatchers.Default) { backend.push(oneDirtyEntry) }
        refreshing.await()
        val signedIn = CompletableDeferred<Unit>()
        val signIn = launch(Dispatchers.Default) {
            backend.signInAnonymously()
            signedIn.complete(Unit)
        }
        // Checkpoint by a bounded wait: a sign-in that does not wait for the renewal completes here, one that does times out.
        withContext(Dispatchers.Default) { withTimeoutOrNull(SIGN_IN_SETTLE_MS) { signedIn.await() } }
        answer.complete(Unit)
        push.join()
        signIn.join()

        assertEquals("user-2", backend.session.first()?.userId, "the account that signed in last is the one the device is on")
        assertEquals("user-2", store.load()?.userId, "and the store agrees")
    }

    @Test
    fun a_session_that_cannot_be_cleared_after_a_confirmed_deletion_is_reported_as_a_cleanup_failure() = runTest {
        // #1254: the server has deleted the account, so the outcome is not a failure whatever the local clear does.
        // The cleanup failure is its own type so the engine can still erase the library and report it.
        val store = ClearFailingSessionStore(sessionExpiringAt(expiresAtEpochMs = null))
        val (backend, _) = backend(store, FakeClock(1_000L)) { jsonOk("""{"deleted":"user-1"}""") }

        val failure = backend.deleteAccount("user-1").exceptionOrNull()

        val cleanup = assertIs<SyncDeletionCleanupException>(failure)
        assertIs<IllegalStateException>(cleanup.cause)
        assertNull(backend.session.first(), "the running process is signed out whatever the store did")
    }

    @Test
    fun a_device_clock_behind_the_server_does_not_read_an_expired_grant_as_live() = runTest {
        // #1236: the claim ends at 10 s by the server's clock. The device is at 5 s, where it still looks live, and
        // the server, whose Date header says 12 s, has already refused it. The grant is read on the server's clock.
        val token = FakeSupabaseServer.accessToken("user-1", syncUntil = "1970-01-01T00:00:10Z")
        val store = InMemorySessionStore(sessionExpiringAt(expiresAtEpochMs = null).copy(accessToken = token))
        val (backend, _) = backend(store, FakeClock(5_000L)) {
            respond(
                "[]",
                HttpStatusCode.OK,
                headersOf(HttpHeaders.ContentType to listOf("application/json"), HttpHeaders.Date to listOf("Thu, 01 Jan 1970 00:00:12 GMT")),
            )
        }
        assertEquals(10_000L, backend.syncGrantedUntil(), "before any response the device's own clock is all there is")

        backend.pull(emptyMap(), accountId = "user-1") {}

        assertFalse(backend.syncGrantedUntil()!! > 5_000L, "the server's 12 s is past the claim's 10 s, whatever the device says")
    }

    /** A session received at [receivedAt] on the device's clock and [issuedAt] on the server's, with a grant that ends at 10 s. */
    private fun mintedSession(receivedAt: Long, issuedAt: Long) = sessionExpiringAt(receivedAt + FakeSupabaseServer.TOKEN_LIFETIME_SECONDS * 1_000L)
        .copy(accessToken = FakeSupabaseServer.accessToken("user-1", syncUntil = "1970-01-01T00:00:10Z", issuedAtEpochMs = issuedAt))

    @Test
    fun a_cold_start_behind_the_server_reads_a_lapsed_grant_as_over_before_any_request() = runTest {
        // #1449: the device runs 7 s behind. The token came at 2 s by its clock, 9 s by the server's. At 4 s here it is
        // 11 s there, past the claim's 10 s, although no response of this process has said so.
        val (backend, requests) = backend(InMemorySessionStore(mintedSession(receivedAt = 2_000L, issuedAt = 9_000L)), FakeClock(4_000L)) { jsonOk("[]") }

        assertEquals(3_000L, backend.syncGrantedUntil(), "10 s on the server's clock is 3 s on this device's")
        assertTrue(requests.isEmpty(), "read from the stored token, without a request")
    }

    @Test
    fun without_a_date_header_the_tokens_offset_still_holds_after_a_response() = runTest {
        // #1449: web. The browser hides the Date header, so a response teaches nothing and the token is what is left.
        val (backend, requests) = backend(InMemorySessionStore(mintedSession(receivedAt = 2_000L, issuedAt = 9_000L)), FakeClock(4_000L)) { jsonOk("[]") }

        backend.pull(emptyMap(), accountId = "user-1") {}.getOrThrow()

        assertTrue(requests.isNotEmpty())
        assertEquals(3_000L, backend.syncGrantedUntil())
    }

    @Test
    fun a_date_header_wins_over_the_offset_the_token_was_minted_with() = runTest {
        // The device's clock was corrected after the token came: now both read 4 s.
        val (backend, _) = backend(InMemorySessionStore(mintedSession(receivedAt = 2_000L, issuedAt = 9_000L)), FakeClock(4_000L)) {
            respond(
                "[]",
                HttpStatusCode.OK,
                headersOf(HttpHeaders.ContentType to listOf("application/json"), HttpHeaders.Date to listOf("Thu, 01 Jan 1970 00:00:04 GMT")),
            )
        }

        backend.pull(emptyMap(), accountId = "user-1") {}.getOrThrow()

        assertEquals(10_000L, backend.syncGrantedUntil())
    }

    @Test
    fun a_device_clock_set_back_since_the_token_came_is_not_corrected_by_it() = runTest {
        // The token came at 100 s on a clock that ran ahead and has been put right since: that stamp is about another clock,
        // and an offset taken from it would keep a lapsed grant alive for as long as the clock was ahead.
        val (backend, _) = backend(InMemorySessionStore(mintedSession(receivedAt = 100_000L, issuedAt = 9_000L)), FakeClock(12_000L)) { jsonOk("[]") }

        assertEquals(10_000L, backend.syncGrantedUntil())
    }

    @Test
    fun a_device_clock_set_forward_since_the_token_came_ends_the_grant_early_until_a_renewal() = runTest {
        // The accepted limit in docs/SYNC.md (#1687). The token came at 2 s here, 9 s there. Two seconds later the clock was
        // set 5 s forward: it reads 9 s and the server 11 s, so the claim's 10 s is really 8 s here.
        val clock = FakeClock(9_000L)
        val renewed = FakeSupabaseServer.accessToken("user-1", syncUntil = "1970-01-01T00:00:20Z", issuedAtEpochMs = 11_000L)
        val (backend, _) = backend(InMemorySessionStore(mintedSession(receivedAt = 2_000L, issuedAt = 9_000L)), clock) {
            jsonOk(sessionBody.replace("fresh-token", renewed))
        }

        assertEquals(3_000L, backend.syncGrantedUntil(), "5 s early, so a lapsed grant never reads as live")

        backend.refreshSession().getOrThrow()

        assertEquals(18_000L, backend.syncGrantedUntil(), "the renewed token knows the clock as it is now")
    }

    @Test
    fun a_retry_after_a_lost_response_finds_the_account_gone_and_erases_the_session() = runTest {
        // #1242: the first call deleted the account and its answer was lost. The retry's token is still live but its user
        // is gone, which the function reports as 410: that is a confirmed deletion, not an expired session.
        val store = InMemorySessionStore(sessionExpiringAt(expiresAtEpochMs = null))
        val (backend, _) = backend(store, FakeClock(1_000L)) {
            respond("""{"error":"account already deleted"}""", HttpStatusCode.Gone, headersOf(HttpHeaders.ContentType, "application/json"))
        }

        assertTrue(backend.deleteAccount("user-1").isSuccess)
        assertNull(backend.session.first())
        assertTrue(store.cleared)
    }

    @Test
    fun an_expired_session_the_server_refuses_erases_nothing_and_reports_a_failure() = runTest {
        // The same refusal from the function, but the token is no longer valid and its renewal is rejected too.
        val store = InMemorySessionStore(sessionExpiringAt(expiresAtEpochMs = null))
        val (backend, _) = backend(store, FakeClock(1_000L)) { request ->
            if (request.url.encodedPath.endsWith("/auth/v1/token")) {
                respond("""{"error":"invalid_grant"}""", HttpStatusCode.BadRequest, headersOf(HttpHeaders.ContentType, "application/json"))
            } else {
                respond("""{"error":"invalid session"}""", HttpStatusCode.Unauthorized, headersOf(HttpHeaders.ContentType, "application/json"))
            }
        }

        assertIs<SyncSessionExpiredException>(backend.deleteAccount("user-1").exceptionOrNull())
    }

    @Test
    fun a_failed_deletion_keeps_the_session() = runTest {
        val store = InMemorySessionStore(sessionExpiringAt(null))
        val (backend, _) = backend(store, FakeClock(1_000L)) { respond("""{"error":"delete failed"}""", HttpStatusCode.InternalServerError) }

        assertTrue(backend.deleteAccount("user-1").isFailure)
        assertNotNull(backend.session.first())
    }

    @Test
    fun a_failed_refresh_signs_the_user_out_rather_than_looping() = runTest {
        // GoTrue single-uses refresh tokens, so once one is rejected every
        // later attempt fails identically. Dropping to signed-out puts the
        // sign-in button back, which is the only thing that can recover.
        val store = InMemorySessionStore(sessionExpiringAt(expiresAtEpochMs = 1_000L))
        val (backend, _) = backend(store, FakeClock(1_000L)) {
            respond("""{"message":"Invalid Refresh Token"}""", HttpStatusCode.BadRequest)
        }

        assertTrue(backend.push(oneDirtyEntry).isFailure)
        assertNull(backend.session.first())
        assertTrue(store.cleared, "the dead session must not survive a restart")
    }

    @Test
    fun an_expired_session_with_no_refresh_token_signs_out() = runTest {
        val store = InMemorySessionStore(sessionExpiringAt(expiresAtEpochMs = 1_000L, refreshToken = null))
        val (backend, _) = backend(store, FakeClock(1_000L)) { respond("", HttpStatusCode.Created) }

        assertTrue(backend.push(oneDirtyEntry).isFailure)
        assertNull(backend.session.first())
    }

    // --- Anonymous sign-in (#98) ------------------------------------------

    @Test
    fun signing_in_anonymously_sends_its_empty_body_through_real_content_negotiation() = runTest {
        // Pins down #98: EmptyBody was file-private, which the JVM's reflective
        // access check for kotlinx.serialization's generated INSTANCE lookup
        // rejected with IllegalAccessException — only visible once a real
        // ContentNegotiation client (not a hand-built request) serializes it.
        val (backend, requests) = backend(InMemorySessionStore(), FakeClock(1_000L)) { jsonOk(sessionBody) }

        val result = backend.signInAnonymously()

        assertTrue(result.isSuccess, "expected success, got: ${result.exceptionOrNull()}")
        assertEquals("/auth/v1/signup", requests.single().url.encodedPath)
    }

    // --- OAuth (ADR 0014) ------------------------------------------------

    @Test
    fun signing_in_stamps_an_absolute_expiry_from_the_relative_one() = runTest {
        val clock = FakeClock(50_000L)
        val (backend, _) = backend(InMemorySessionStore(), clock) { jsonOk(sessionBody) }

        backend.beginOAuth(OAuthProvider.GITHUB, REDIRECT)
        val session = backend.completeOAuth("auth-code").getOrNull()

        assertNotNull(session)
        assertEquals(50_000L + 3_600_000L, session.expiresAtEpochMs, "expires_in is relative; only an absolute stamp survives being persisted")
    }

    @Test
    fun the_authorize_url_carries_the_provider_redirect_and_a_hashed_challenge() = runTest {
        val (backend, _) = backend(InMemorySessionStore(), FakeClock(1_000L)) { jsonOk(sessionBody) }

        val url = backend.beginOAuth(OAuthProvider.GITHUB, REDIRECT).getOrThrow()

        assertTrue(url.startsWith("$BASE_URL/auth/v1/authorize"), "unexpected endpoint: $url")
        assertTrue(url.contains("provider=github"), "missing provider: $url")
        assertTrue(url.contains("code_challenge="), "missing challenge: $url")
        // s256, never `plain` — `plain` sends the verifier itself, which
        // protects nothing against an intercepted redirect.
        assertTrue(url.contains("code_challenge_method=s256"), "missing or wrong method: $url")
        assertFalse(url.contains(" "), "the redirect must be url-encoded: $url")
    }

    @Test
    fun the_exchange_sends_the_verifier_that_produced_the_challenge() = runTest {
        val (backend, requests) = backend(InMemorySessionStore(), FakeClock(1_000L)) { jsonOk(sessionBody) }

        val url = backend.beginOAuth(OAuthProvider.GITHUB, REDIRECT).getOrThrow()
        backend.completeOAuth("auth-code").getOrThrow()

        val exchange = requests.last()
        assertEquals("pkce", exchange.url.parameters["grant_type"])
        // The verifier itself never appears in the browser URL — only its hash
        // does. That asymmetry is the whole mechanism.
        val body = (exchange.body as TextContent).text
        assertTrue(body.contains("\"auth_code\":\"auth-code\""), "unexpected body: $body")
        assertTrue(body.contains("code_verifier"), "unexpected body: $body")
        val verifier = Regex("\"code_verifier\":\"([^\"]+)\"").find(body)!!.groupValues[1]
        assertFalse(url.contains(verifier), "the verifier must not travel in the authorize URL")
    }

    @Test
    fun completing_without_starting_fails_rather_than_sending_a_blank_verifier() = runTest {
        val (backend, requests) = backend(InMemorySessionStore(), FakeClock(1_000L)) { jsonOk(sessionBody) }

        val result = backend.completeOAuth("auth-code")

        assertTrue(result.isFailure, "a redirect with no attempt behind it is not a sign-in")
        assertTrue(requests.isEmpty(), "nothing should reach the network")
    }

    @Test
    fun a_verifier_is_single_use() = runTest {
        val (backend, _) = backend(InMemorySessionStore(), FakeClock(1_000L)) { jsonOk(sessionBody) }
        backend.beginOAuth(OAuthProvider.GITHUB, REDIRECT)
        backend.completeOAuth("auth-code").getOrThrow()

        val second = backend.completeOAuth("another-code")

        assertTrue(second.isFailure, "replaying a redirect must not redeem a second code against the same verifier")
    }

    @Test
    fun a_rejected_exchange_is_reported_and_clears_the_attempt() = runTest {
        val (backend, _) = backend(InMemorySessionStore(), FakeClock(1_000L)) {
            respond("""{"error":"invalid_grant","error_description":"code challenge does not match"}""", HttpStatusCode.BadRequest)
        }
        backend.beginOAuth(OAuthProvider.GITHUB, REDIRECT)

        val result = backend.completeOAuth("auth-code")

        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()?.message.orEmpty().contains("code challenge does not match"))
        assertTrue(backend.completeOAuth("auth-code").isFailure, "a burnt verifier must not be retried")
    }

    private companion object {
        const val BASE_URL = "https://project.supabase.co"
        const val SIGN_IN_SETTLE_MS = 500L
        const val REDIRECT = "muviss://auth-callback"
    }
}
