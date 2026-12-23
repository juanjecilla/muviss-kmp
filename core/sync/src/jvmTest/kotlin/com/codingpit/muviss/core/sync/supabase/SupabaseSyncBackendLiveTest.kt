package com.codingpit.muviss.core.sync.supabase

import com.codingpit.muviss.core.sync.CollectionEntryChange
import com.codingpit.muviss.core.sync.SyncBackendId
import com.codingpit.muviss.core.sync.SyncChangeSet
import com.codingpit.muviss.core.sync.SyncPage
import com.codingpit.muviss.core.sync.SyncSession
import com.codingpit.muviss.core.sync.SyncSessionExpiredException
import com.codingpit.muviss.core.sync.SyncSessionStore
import com.codingpit.muviss.core.sync.SyncTable
import com.codingpit.muviss.core.sync.SyncWriteRefusedException
import com.codingpit.muviss.core.testing.FakeClock
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.api.createClientPlugin
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.junit.Assume.assumeTrue
import java.net.URI
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * `SupabaseSyncBackend` over real HTTP, against the local Supabase stack
 * (`supabase start` from this repo's `supabase/` directory). Everything else in
 * the sync suites goes through `FakeSupabaseServer` or a canned `MockEngine`;
 * this is the one place the real client meets a real PostgREST and GoTrue.
 *
 * **Skipped unless `MUVISS_SUPABASE_LIVE=1`**, so the default run and CI never
 * touch it. Run it with the stack's values from `supabase status -o env`:
 *
 * ```
 * MUVISS_SUPABASE_LIVE=1 \
 * MUVISS_SUPABASE_URL=http://127.0.0.1:54321 \
 * MUVISS_SUPABASE_ANON_KEY=... \
 * MUVISS_SUPABASE_SERVICE_ROLE_KEY=... \
 * ./gradlew :core:sync:jvmTest --tests '*SupabaseSyncBackendLiveTest*' --rerun
 * ```
 *
 * Every account is granted the entitlement (a service-role write) before it signs in, since the synced tables need a
 * live `sync_until` claim; the unpaid case turns that off. `delete_account_removes_the_user_and_their_rows` also needs
 * `MUVISS_SUPABASE_FUNCTIONS_URL` (a loopback address serving `supabase/functions/delete-account`, for instance
 * `denoland/deno run -A` on the stack's Docker network with `SUPABASE_URL`, `SUPABASE_ANON_KEY` and
 * `SUPABASE_SERVICE_ROLE_KEY` set); without it that one test is skipped.
 *
 * It refuses any URL that is not loopback, and it fails (rather than skips)
 * when the gate is on but the URL or a key is missing. Each test creates its
 * own account through the admin API. Keys are read from the environment and
 * never written anywhere.
 */
class SupabaseSyncBackendLiveTest {

    @Test
    fun push_then_pull_round_trips_a_rating() = runBlocking {
        val rig = Rig.create(liveConfig())
        try {
            rig.backend.push(SyncChangeSet(collectionEntries = listOf(entry("tmdb:movie:603", rating = 5, updatedAt = 1_000)))).getOrThrow()
            assertEquals(listOf("tmdb:movie:603" to 5), rig.pullCollection().map { it.mediaId to it.rating })
        } finally {
            rig.close()
        }
    }

    @Test
    fun a_newer_null_rating_clears_the_column() = runBlocking {
        val rig = Rig.create(liveConfig())
        try {
            rig.backend.push(SyncChangeSet(collectionEntries = listOf(entry("tmdb:movie:1", rating = 3, updatedAt = 1_000)))).getOrThrow()
            rig.backend.push(SyncChangeSet(collectionEntries = listOf(entry("tmdb:movie:1", rating = null, updatedAt = 2_000)))).getOrThrow()
            assertEquals(listOf<Int?>(null), rig.pullCollection().map { it.rating })
        } finally {
            rig.close()
        }
    }

    @Test
    fun a_stale_write_is_accepted_but_the_newer_row_survives() = runBlocking {
        val rig = Rig.create(liveConfig())
        try {
            rig.backend.push(SyncChangeSet(collectionEntries = listOf(entry("tmdb:movie:2", rating = 4, updatedAt = 2_000)))).getOrThrow()
            // The trigger rewrites a stale NEW back to OLD, so the push still answers 2xx.
            rig.backend.push(SyncChangeSet(collectionEntries = listOf(entry("tmdb:movie:2", rating = 1, updatedAt = 1_000)))).getOrThrow()
            assertEquals(listOf<Int?>(4), rig.pullCollection().map { it.rating })
        } finally {
            rig.close()
        }
    }

    @Test
    fun thirty_rows_come_back_in_one_page_and_then_an_empty_request_ends_the_pull() = runBlocking {
        val rig = Rig.create(liveConfig())
        try {
            val rows = (1..30).map { entry("tmdb:movie:$it", rating = it % 5 + 1, updatedAt = 1_000) }
            rig.backend.push(SyncChangeSet(collectionEntries = rows)).getOrThrow()

            rig.requests.clear()
            val pages = mutableListOf<SyncPage>()
            rig.backend.pull(emptyMap()) { pages += it }.getOrThrow()

            val collectionPages = pages.filter { it.table == SyncTable.COLLECTION_ENTRY }
            assertEquals(1, collectionPages.size, "expected one page of collection rows")
            assertEquals(30, collectionPages.single().changes.collectionEntries.size)
            // One request returned the rows, a second came back empty and ended the drain (ADR 0020).
            assertEquals(2, rig.requests.count { it.contains(COLLECTION_REMOTE) }, "rows page, then an empty page")
        } finally {
            rig.close()
        }
    }

    @Test
    fun an_expired_access_token_is_refreshed_and_the_refresh_token_rotates() = runBlocking {
        val rig = Rig.create(liveConfig())
        try {
            // Expired on the device's clock, so the backend refreshes before the first request.
            rig.store.save(rig.signedIn.copy(accessToken = "expired-token", expiresAtEpochMs = 0))
            assertTrue(rig.pullCollection().isEmpty())

            val after = assertNotNull(rig.store.current, "the session was cleared, not refreshed")
            assertNotEquals("expired-token", after.accessToken)
            // A null replacement would pass assertNotEquals and leave a session that cannot refresh again.
            val rotated = assertNotNull(after.refreshToken, "the refreshed session has no refresh token")
            assertNotEquals(rig.signedIn.refreshToken, rotated, "GoTrue rotates the refresh token")
        } finally {
            rig.close()
        }
    }

    @Test
    fun a_garbage_token_with_no_refresh_token_is_refused_as_an_expired_session() = runBlocking {
        val rig = Rig.create(liveConfig())
        try {
            rig.store.save(rig.signedIn.copy(accessToken = "garbage-token", refreshToken = null, expiresAtEpochMs = null))
            val result = rig.backend.pull(emptyMap()) { }
            assertIs<SyncSessionExpiredException>(result.exceptionOrNull())
            Unit // JUnit 4 needs a void test; assertIs returns the exception
        } finally {
            rig.close()
        }
    }

    /**
     * #287 steps 1-2, at the backend: the paid gate as the real GoTrue, PostgREST and token hook answer it. The
     * webhook is stood in for by a service-role write of the `entitlement` row, which is all its handler does.
     */
    @Test
    fun an_unpaid_account_is_refused_and_a_grant_reaches_it_through_one_refresh() = runBlocking {
        val rig = Rig.create(liveConfig(), entitled = false)
        try {
            rig.serviceInsert("collection_entry", entryRowJson(rig.signedIn.userId, "tmdb:movie:7"))
            assertNull(rig.backend.syncGrantedUntil(), "a token minted before any grant carries no claim")
            assertNull(rig.backend.fetchEntitlement().getOrThrow(), "never paid: no row")
            assertFailsWith<SyncWriteRefusedException> {
                rig.backend.push(SyncChangeSet(collectionEntries = listOf(entry("tmdb:movie:8", rating = 1, updatedAt = 1_000)))).getOrThrow()
            }
            assertEquals(emptyList(), rig.pullCollection().map { it.mediaId }, "a row exists, and the pull still answers 200 []")

            val endsAt = System.currentTimeMillis() + 3_600_000L
            rig.serviceInsert("entitlement", """{"user_id":"${rig.signedIn.userId}","active":true,"expires_at":"${java.time.Instant.ofEpochMilli(endsAt)}"}""")
            assertNull(rig.backend.syncGrantedUntil(), "a grant reaches only tokens minted after it")
            val refreshesBefore = rig.requests.count { "/auth/v1/token" in it }
            rig.backend.refreshSession().getOrThrow()

            assertEquals(1, rig.requests.count { "/auth/v1/token" in it } - refreshesBefore)
            val claim = assertNotNull(rig.backend.syncGrantedUntil())
            assertTrue(kotlin.math.abs(claim - endsAt) < 1_000L, "the claim is the grant's end: $claim vs $endsAt")
            val entitlement = assertNotNull(rig.backend.fetchEntitlement().getOrThrow())
            assertTrue(entitlement.active && kotlin.math.abs((entitlement.expiresAtEpochMs ?: 0L) - endsAt) < 1_000L, "$entitlement")
            rig.backend.push(SyncChangeSet(collectionEntries = listOf(entry("tmdb:movie:8", rating = 1, updatedAt = 1_000)))).getOrThrow()
            assertEquals(setOf("tmdb:movie:7", "tmdb:movie:8"), rig.pullCollection().map { it.mediaId }.toSet())
        } finally {
            rig.close()
        }
    }

    /**
     * #287 step 3, at the backend. Needs `delete-account` served somewhere: `MUVISS_SUPABASE_FUNCTIONS_URL` (its
     * requests under `/functions/v1` go there instead of to the stack's gateway). Skipped without it.
     */
    @Test
    fun delete_account_removes_the_user_and_their_rows() = runBlocking {
        val functionsUrl = System.getenv("MUVISS_SUPABASE_FUNCTIONS_URL")
        assumeTrue("set MUVISS_SUPABASE_FUNCTIONS_URL to a served delete-account", functionsUrl != null)
        val rig = Rig.create(liveConfig(), functionsUrl)
        try {
            rig.backend.push(SyncChangeSet(collectionEntries = listOf(entry("tmdb:movie:9", rating = 2, updatedAt = 1_000)))).getOrThrow()

            rig.backend.deleteAccount(rig.signedIn.userId).getOrThrow()

            assertEquals(404, rig.adminUserStatus(rig.signedIn.userId), "auth.users no longer has them")
            assertEquals(emptyList(), rig.serviceRows("collection_entry", rig.signedIn.userId), "the rows went by cascade")
            assertEquals(emptyList(), rig.serviceRows("entitlement", rig.signedIn.userId))
        } finally {
            rig.close()
        }
    }
}

private fun entryRowJson(userId: String, mediaId: String) = """{"user_id":"$userId","media_id":"$mediaId","media_type":"MOVIE","title":"Seeded","production_status":"RELEASED","added_at_epoch_ms":1,"updated_at_epoch_ms":1}"""

private const val COLLECTION_REMOTE = "collection_entry"
private val LOOPBACK = setOf("127.0.0.1", "localhost", "[::1]")

private data class Live(val url: String, val anon: String, val service: String)

/** Skips unless the gate is on; fails, not skips, when the gate is on and the setup is wrong. */
private fun liveConfig(): Live {
    assumeTrue("set MUVISS_SUPABASE_LIVE=1 to run against the local Supabase stack", System.getenv("MUVISS_SUPABASE_LIVE") == "1")
    val url = System.getenv("MUVISS_SUPABASE_URL")?.trimEnd('/') ?: error("MUVISS_SUPABASE_URL is required with MUVISS_SUPABASE_LIVE=1")
    val host = URI(url).host.orEmpty()
    check(host in LOOPBACK) { "MUVISS_SUPABASE_URL must be loopback (127.0.0.1, localhost or [::1]); this test creates accounts" }
    val anon = System.getenv("MUVISS_SUPABASE_ANON_KEY") ?: error("MUVISS_SUPABASE_ANON_KEY is required with MUVISS_SUPABASE_LIVE=1")
    val service = System.getenv("MUVISS_SUPABASE_SERVICE_ROLE_KEY") ?: error("MUVISS_SUPABASE_SERVICE_ROLE_KEY is required with MUVISS_SUPABASE_LIVE=1")
    return Live(url, anon, service)
}

private fun entry(mediaId: String, rating: Int?, updatedAt: Long) = CollectionEntryChange(
    mediaId = mediaId,
    mediaType = "MOVIE",
    title = "Live $mediaId",
    posterUrl = null,
    releaseYear = 1999,
    productionStatus = "RELEASED",
    totalEpisodes = 0,
    airedEpisodes = 0,
    favorite = false,
    genres = "",
    runtimeMinutes = null,
    addedAtEpochMs = updatedAt,
    updatedAtEpochMs = updatedAt,
    deleted = false,
    rating = rating,
    note = null,
)

private class InMemorySessionStore : SyncSessionStore {
    var current: SyncSession? = null
        private set

    override suspend fun load(): SyncSession? = current

    override suspend fun save(session: SyncSession) {
        current = session
    }

    override suspend fun clear() {
        current = null
    }
}

@Serializable
private data class TokenResponse(
    @SerialName("access_token") val accessToken: String,
    @SerialName("refresh_token") val refreshToken: String,
    @SerialName("expires_in") val expiresIn: Long,
    val user: UserRef,
)

@Serializable
private data class UserRef(val id: String)

/** A real HTTP client, one freshly created and signed-in account, and the backend over them. */
private class Rig private constructor(
    private val client: HttpClient,
    val store: InMemorySessionStore,
    val requests: MutableList<String>,
    val signedIn: SyncSession,
    val backend: SupabaseSyncBackend,
    private val live: Live,
) {
    /** A write as the service role, which is how the webhook and an operator reach a table the client cannot write. */
    suspend fun serviceInsert(table: String, rowJson: String) {
        val response = client.post("${live.url}/rest/v1/$table") {
            header("apikey", live.service)
            header(HttpHeaders.Authorization, "Bearer ${live.service}")
            header("Prefer", "resolution=merge-duplicates,return=minimal")
            contentType(ContentType.Application.Json)
            setBody("[$rowJson]")
        }
        check(response.status.isSuccess()) { "service insert into $table failed: ${response.status}" }
    }

    /** [table]'s rows for [userId] as the service role sees them, as raw JSON objects' text. */
    suspend fun serviceRows(table: String, userId: String): List<String> {
        val response = client.get("${live.url}/rest/v1/$table?user_id=eq.$userId&select=user_id") {
            header("apikey", live.service)
            header(HttpHeaders.Authorization, "Bearer ${live.service}")
        }
        check(response.status.isSuccess()) { "service read of $table failed: ${response.status}" }
        val body = response.bodyAsText()
        return if (body == "[]") emptyList() else Json.parseToJsonElement(body).let { (it as kotlinx.serialization.json.JsonArray).map { row -> row.toString() } }
    }

    /** The admin API's status for [userId]: 200 while the user exists, 404 once they are gone. */
    suspend fun adminUserStatus(userId: String): Int = client.get("${live.url}/auth/v1/admin/users/$userId") {
        header("apikey", live.service)
        header(HttpHeaders.Authorization, "Bearer ${live.service}")
    }.status.value

    suspend fun pullCollection(): List<CollectionEntryChange> {
        val rows = mutableListOf<CollectionEntryChange>()
        backend.pull(emptyMap()) { page -> rows += page.changes.collectionEntries }.getOrThrow()
        return rows
    }

    fun close() = client.close()

    companion object {
        private val json = Json { ignoreUnknownKeys = true }

        suspend fun create(live: Live, functionsUrl: String? = null, entitled: Boolean = true): Rig {
            val requests = mutableListOf<String>()
            val client = HttpClient(OkHttp) {
                install(ContentNegotiation) { json(json) }
                install(
                    createClientPlugin("LiveRequestLog") {
                        onRequest { request, _ ->
                            requests += request.url.buildString()
                            // Edge functions served outside the stack's own gateway (see the delete-account test).
                            if (functionsUrl != null && request.url.build().encodedPath.startsWith("/functions/v1/")) {
                                val target = URI(functionsUrl)
                                request.url.host = target.host
                                request.url.port = target.port
                            }
                        }
                    },
                )
            }
            // Every failure after this point must close the client; the caller never receives a Rig to close.
            var handedOver = false
            try {
                val email = "sync-live-${UUID.randomUUID()}@muviss.test"
                val password = "Live-${UUID.randomUUID()}-Aa1"

                val created = client.post("${live.url}/auth/v1/admin/users") {
                    header("apikey", live.service)
                    header(HttpHeaders.Authorization, "Bearer ${live.service}")
                    contentType(ContentType.Application.Json)
                    setBody("""{"email":"$email","password":"$password","email_confirm":true}""")
                }
                check(created.status.isSuccess()) { "admin user creation failed: ${created.status}" }
                // Every synced table needs a live `sync_until` claim since #283; the token hook stamps it at sign-in.
                if (entitled) {
                    val userId = json.decodeFromString(UserRef.serializer(), created.bodyAsText()).id
                    val grant = client.post("${live.url}/rest/v1/entitlement") {
                        header("apikey", live.service)
                        header(HttpHeaders.Authorization, "Bearer ${live.service}")
                        contentType(ContentType.Application.Json)
                        setBody("""[{"user_id":"$userId","active":true}]""")
                    }
                    check(grant.status.isSuccess()) { "granting the entitlement failed: ${grant.status}" }
                }

                val token = client.post("${live.url}/auth/v1/token?grant_type=password") {
                    header("apikey", live.anon)
                    contentType(ContentType.Application.Json)
                    setBody("""{"email":"$email","password":"$password"}""")
                }
                check(token.status.isSuccess()) { "password sign-in failed: ${token.status}" }
                val body = json.decodeFromString(TokenResponse.serializer(), token.bodyAsText())

                val session = SyncSession(
                    backendId = SyncBackendId.SUPABASE,
                    userId = body.user.id,
                    email = email,
                    accessToken = body.accessToken,
                    refreshToken = body.refreshToken,
                    expiresAtEpochMs = System.currentTimeMillis() + body.expiresIn * 1000,
                )
                val store = InMemorySessionStore().also { it.save(session) }
                val backend = SupabaseSyncBackend(client, live.url, live.anon, store, FakeClock(System.currentTimeMillis()))
                return Rig(client, store, requests, session, backend, live).also { handedOver = true }
            } finally {
                if (!handedOver) client.close()
            }
        }
    }
}
