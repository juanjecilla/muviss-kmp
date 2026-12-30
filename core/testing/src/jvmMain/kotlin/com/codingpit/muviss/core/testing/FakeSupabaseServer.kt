package com.codingpit.muviss.core.testing

import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readBuffer
import kotlinx.coroutines.delay
import kotlinx.io.readByteArray
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.io.IOException
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Base64

/**
 * A stand-in for a Supabase project, at the HTTP boundary.
 *
 * Sync's failures lived on the far side of the `SyncBackend` seam, which the
 * old in-memory fake replaced wholesale: it never serialised a request, so a
 * push that silently omitted `"rating": null` looked identical to one that
 * cleared it; and it never truncated a response, so a pull cut off at the
 * server's row cap looked identical to a complete one. This fake is a Ktor
 * [MockEngine] handler that speaks the wire format, so the real
 * `SupabaseSyncBackend` and the real `SyncEngine` both run against it and can
 * fail in the ways the real server makes them fail.
 *
 * What it implements, and where the real behaviour comes from:
 *
 * - **`Prefer: resolution=merge-duplicates` with PostgREST's column-union
 *   rule.** PostgREST builds one `INSERT ... ON CONFLICT DO UPDATE SET c =
 *   EXCLUDED.c` over the *union* of the keys in the request body. A key
 *   present in some objects and absent in others is written as `NULL` for the
 *   ones missing it; a key absent from *every* object is not in the statement
 *   at all, so the stored column is left as it was. That second half is how a
 *   client that omits nulls can never clear a column. Without that `Prefer` a
 *   POST is a plain insert, and a row that already exists is `409` / `23505`.
 * - **A filtered `PATCH`** (`?server_seq=eq.N`, any filter [select] takes),
 *   answered as `Prefer: return=representation` is: the updated rows, `[]`
 *   when the filter matched none. It runs the same update trigger. It is how
 *   the Display Preferences group is written only over the copy it was
 *   merged with (ADR 0036, #801). Under the paid gate it matches nothing, as
 *   RLS's `using` makes it, so an unentitled `PATCH` is `200 []`.
 * - **The last-write-wins trigger** (`discard_stale_write()` in
 *   `supabase/migrations`): an update whose `updated_at_epoch_ms` is strictly
 *   older than the stored row's is discarded and the old row — including its
 *   `server_seq` — is kept, and the response is still 2xx.
 * - **The future-timestamp clamp**: an incoming `updated_at_epoch_ms` is
 *   capped at server-now plus [clampSlackMs] before the comparison. An
 *   `episode_play` removal time is capped apart, at that ceiling or five
 *   minutes past the viewing, whichever is later (#1709).
 * - **`server_seq`**, stamped from one sequence shared by every table. Both
 *   the insert trigger and the update trigger draw from it, so an upsert that
 *   lands on an existing row consumes *two* values — sequence gaps are normal
 *   and a client must not assume density.
 * - **`order`, `limit`, `offset` and the `gt`/`gte`/`lt`/`lte`/`eq`/`neq`
 *   filters** on any column, and **`max_rows`** ([maxRows]): the response is
 *   cut to `min(limit, maxRows)` rows, silently, with a 200. Without `order`
 *   the result is in primary-key order, which is not any order a client
 *   should rely on.
 * - **RLS by bearer token**: each registered token maps to one user, reads and
 *   writes see only that user's rows, and an unknown or revoked token is a
 *   `401`.
 * - **The paid gate** (ADR 0019, `20261126000000_entitlement.sql` and
 *   `20261126000100_sync_requires_entitlement.sql`, with taste profile in
 *   `20261126000200_taste_profile_requires_entitlement.sql`): tokens are JWT-shaped
 *   ([accessToken]) and every synced table requires a `sync_until` claim in
 *   the future by [serverClock]. Without one a push is `403` / `42501` and a
 *   pull is a silent `200 []`. Tokens are minted with the claim the token hook
 *   would stamp from the user's `entitlement` row *at that moment*, so a grant
 *   ([grantEntitlement]) reaches only tokens minted after it. The
 *   `entitlement` table is readable by its owner (`[]` when there is no row)
 *   and refuses client writes (`403` / `42501`).
 * - **`functions/v1/delete-account`**: deletes the bearer's user and, by
 *   cascade, every row and the entitlement; their refresh tokens die with
 *   them. A push with the still-valid access token is then `409` / `23503`.
 * - **Injectable failures and latency**: [failWith], [dropConnection],
 *   [latencyMs] and the [onRequest] hook, which is how a test edits a local
 *   row *while* a push is in flight.
 * - **Just enough GoTrue** for token refresh: `/auth/v1/token` for
 *   `refresh_token` grants (which rotates both tokens), `pkce` code exchanges
 *   (see [issueOAuthCode]) and `/auth/v1/signup`
 *   for anonymous sign-in, so a session can expire and an account can switch.
 *
 * It parses and validates request bodies against a schema mirroring
 * `supabase/migrations`: an unknown column is `PGRST204` and a `NULL` in a
 * `NOT NULL` column is `23502`, both `400`. If the migration and this schema
 * drift apart the fake is wrong, not the client, so change them together.
 *
 * Not modelled: commit-order visibility of concurrent sequence values (two
 * transactions committing out of sequence order), which the design bounds with
 * a periodic full reconcile rather than tests.
 */
class FakeSupabaseServer(
    /** Supabase's `[api] max_rows` (`supabase/config.toml`). The hosted project's value is not known, so tests run several. */
    var maxRows: Int = 1000,
    /** The server's clock, as epoch milliseconds. Tests pass a controllable one to age rows past the clamp window. */
    private val serverClock: () -> Long = { System.currentTimeMillis() },
    /** How far ahead of server time an `updated_at_epoch_ms` may be before it is clamped down. */
    val clampSlackMs: Long = 60_000L,
    /** Set false to model the schema as it was before the clamp existed. */
    var clampFutureTimestamps: Boolean = true,
) {

    /**
     * Tables the project does not have yet, as on a project whose migrations stop before theirs: every request to
     * one is PostgREST's `404` / `PGRST205`, as for a name it never had. Rows already stored stay, unreachable.
     */
    @Volatile var missingTables: Set<String> = emptySet()

    /** One HTTP request as the server received it. */
    class Request(
        val method: String,
        val path: String,
        val query: Map<String, String>,
        val headers: Map<String, String>,
        val body: String,
    ) {
        /** The table a `/rest/v1/<table>` request addressed, or null for anything else. */
        val table: String? get() = path.removePrefix("/rest/v1/").takeIf { path.startsWith("/rest/v1/") }

        /** A write to a table: an upsert or insert (POST), or a conditional update (PATCH). */
        val isUpsert: Boolean get() = (method == "POST" || method == "PATCH") && table != null
        val isSelect: Boolean get() = method == "GET" && table != null

        /** The rows of a write's body, parsed: an upsert's array, or a PATCH's one object. Empty for a request that carried none. */
        val rows: List<JsonObject>
            get() = when (val parsed = if (body.isBlank()) null else Json.parseToJsonElement(body)) {
                null -> emptyList()
                is JsonObject -> listOf(parsed)
                else -> (parsed as JsonArray).map { it as JsonObject }
            }
    }

    private class Fault(val matches: (Request) -> Boolean, val status: Int?, val body: String, var remaining: Int)

    private val lock = Any()
    private val recorded = mutableListOf<Request>()
    private val faults = mutableListOf<Fault>()

    /** Access token to user id. A token missing from here is an unauthorized request. */
    private val accessTokens = mutableMapOf<String, String>()

    /** Refresh token to user id. Single use: redeeming one rotates it. */
    private val refreshTokens = mutableMapOf<String, String>()
    private val oauthCodes = mutableMapOf<String, String>()
    private class EntitlementRow(val active: Boolean, val expiresAtEpochMs: Long?)

    /** `public.entitlement`, by user id. Written only by the test (standing in for the webhook); clients may read their own row. */
    private val entitlements = mutableMapOf<String, EntitlementRow>()

    /** Users removed by `delete-account`. Their access tokens still verify — a JWT outlives its user — but every row and the user itself are gone. */
    private val deletedUsers = mutableSetOf<String>()
    private var nextSeq = 1L
    private var nextUser = 1
    private var nextToken = 1

    /** table name to (user id + key) to the stored row. */
    private val stores = mutableMapOf<String, MutableMap<String, MutableMap<String, JsonElement>>>()

    /** Milliseconds every request waits before being answered — real time, since the mock engine runs off the test scheduler. */
    var latencyMs: Long = 0L

    /**
     * Runs after a request is recorded and before it is processed. A test that
     * wants to edit a local row *during* a push does it here, then returns and
     * lets the write land — the interleaving a real network gives for free.
     * May suspend, which is how a test holds a request open.
     */
    var onRequest: (suspend (Request) -> Unit)? = null

    /** The mock engine to build an `HttpClient` over. */
    val engine: MockEngine = MockEngine { request -> handle(request) }

    /** Every request received so far, oldest first. */
    val requests: List<Request> get() = synchronized(lock) { recorded.toList() }

    fun requestsTo(table: String, method: String? = null): List<Request> = requests.filter { it.table == table && (method == null || it.method == method) }

    fun clearRecordedRequests() = synchronized(lock) { recorded.clear() }

    // ------------------------------------------------------------- accounts ---

    /**
     * Registers a user with a live access token and refresh token, as if they
     * had signed in. Returns the access token.
     *
     * [entitled] (the default, because nearly every test is about syncing)
     * gives the user an `entitlement` row with no end date, and the default
     * [accessToken] carries the matching `sync_until` claim — what a paid user's
     * sign-in gets from the token hook. Pass `false` for a user who never paid:
     * no row, and a token without the claim.
     */
    fun signUp(
        userId: String,
        entitled: Boolean = true,
        accessToken: String = accessToken(userId, syncUntil = if (entitled) SYNC_FOREVER else null),
        refreshToken: String = "refresh-$userId",
    ): String = synchronized(lock) {
        if (entitled) entitlements[userId] = EntitlementRow(active = true, expiresAtEpochMs = null) else entitlements.remove(userId)
        accessTokens[accessToken] = userId
        refreshTokens[refreshToken] = userId
        accessToken
    }

    /**
     * What the RevenueCat webhook does on a purchase: writes [userId]'s
     * `entitlement` row. Like the real server, tokens already handed out keep
     * the claim they were minted with — only a refresh (or a new sign-in) picks
     * this up.
     */
    fun grantEntitlement(userId: String, expiresAtEpochMs: Long? = null) = synchronized(lock) {
        entitlements[userId] = EntitlementRow(active = true, expiresAtEpochMs = expiresAtEpochMs)
    }

    /** What an `EXPIRATION` event does: the row stays, inactive. Existing tokens keep their claim until it passes or they are replaced. */
    fun revokeEntitlement(userId: String) = synchronized(lock) {
        entitlements[userId] = EntitlementRow(active = false, expiresAtEpochMs = entitlements[userId]?.expiresAtEpochMs)
    }

    /** Whether [userId] has been deleted through `delete-account`. */
    fun isDeleted(userId: String): Boolean = synchronized(lock) { userId in deletedUsers }

    /** Makes [accessToken] stop working, as if it had expired; the next request carrying it is a 401. */
    fun expireAccessToken(accessToken: String) = synchronized(lock) { accessTokens.remove(accessToken) }

    /** Makes [refreshToken] stop working, as if the session had been revoked; redeeming it is a 400. */
    fun revokeRefreshToken(refreshToken: String) = synchronized(lock) { refreshTokens.remove(refreshToken) }

    // ------------------------------------------------------------- failures ---

    /** Answers matching requests with [status] instead of processing them, [times] times. */
    fun failWith(
        status: Int,
        body: String = """{"message":"injected failure"}""",
        times: Int = Int.MAX_VALUE,
        matching: (Request) -> Boolean = { true },
    ) = synchronized(lock) { faults += Fault(matching, status, body, times) }

    /** Fails matching requests as a dropped connection would — an exception, not a response. */
    fun dropConnection(times: Int = Int.MAX_VALUE, matching: (Request) -> Boolean = { true }) = synchronized(lock) { faults += Fault(matching, null, "", times) }

    fun clearFailures() = synchronized(lock) { faults.clear() }

    // ----------------------------------------------------------------- data ---

    /** [table]'s rows for [userId], in key order, as the server stores them (including `user_id` and `server_seq`). */
    fun rows(table: String, userId: String): List<JsonObject> = synchronized(lock) {
        store(table).filterKeys { it.startsWith("$userId|") }.toSortedMap().values.map { JsonObject(it) }
    }

    /** The stored row of [table] for [userId] with primary key [key] (its key columns joined by `|`, in schema order), or null. */
    fun row(table: String, userId: String, key: String): JsonObject? = synchronized(lock) { store(table)["$userId|$key"]?.let { JsonObject(it) } }

    /** Writes [row] as [userId] would have upserted it, so it goes through the same trigger logic — clamp, staleness, `server_seq`. */
    fun seed(table: String, userId: String, row: JsonObject) {
        val result = synchronized(lock) { upsert(schemaOf(table), userId, listOf(row), merge = true) }
        check(result == null) { "seed rejected: $result" }
    }

    /**
     * Replaces a single-row table's stored row as the pre-#813 last-write-wins trigger did: the new row wins whatever
     * its stamp, where [seed] would keep the earlier choice. For a table with no key columns, such as
     * `muted_genre_choice`, the account's row is the only one.
     */
    fun replaceAsLegacyWrite(table: String, userId: String, row: JsonObject) {
        synchronized(lock) { store(table).remove("$userId|") }
        seed(table, userId, row)
    }

    /** The highest `server_seq` handed out so far. */
    fun lastSeq(): Long = synchronized(lock) { nextSeq - 1 }

    // -------------------------------------------------------------- handler ---

    private suspend fun MockRequestHandleScope.handle(request: HttpRequestData): HttpResponseData {
        val recordedRequest = request.toRecorded()
        synchronized(lock) { recorded += recordedRequest }
        if (latencyMs > 0) delay(latencyMs)
        onRequest?.invoke(recordedRequest)
        injectedFault(recordedRequest)?.let { fault ->
            val status = fault.status ?: throw IOException("injected connection failure")
            return json(fault.body, HttpStatusCode.fromValue(status))
        }
        return when {
            recordedRequest.path == "/auth/v1/token" -> synchronized(lock) {
                if (recordedRequest.body.contains("auth_code")) exchangeOAuthCode(recordedRequest) else refresh(recordedRequest)
            }

            recordedRequest.path == "/auth/v1/signup" -> synchronized(lock) { signUpAnonymously() }

            recordedRequest.path == "/auth/v1/logout" -> respond("", HttpStatusCode.NoContent)

            recordedRequest.path == "/functions/v1/delete-account" -> synchronized(lock) { deleteAccount(recordedRequest) }

            recordedRequest.table != null -> synchronized(lock) { rest(recordedRequest) }

            else -> json("""{"message":"no route"}""", HttpStatusCode.NotFound)
        }
    }

    private fun injectedFault(request: Request): Fault? = synchronized(lock) {
        val fault = faults.firstOrNull { it.remaining > 0 && it.matches(request) } ?: return null
        fault.remaining--
        fault
    }

    private fun MockRequestHandleScope.json(body: String, status: HttpStatusCode = HttpStatusCode.OK): HttpResponseData = respond(body, status, headersOf(HttpHeaders.ContentType, "application/json"))

    private suspend fun HttpRequestData.toRecorded(): Request = Request(
        method = method.value,
        path = url.encodedPath,
        query = url.parameters.entries().associate { (name, values) -> name to values.first() },
        headers = headers.entries().associate { (name, values) -> name to values.joinToString(",") },
        body = bodyText(),
    )

    private suspend fun HttpRequestData.bodyText(): String = when (val content = body) {
        is TextContent -> content.text
        is OutgoingContent.ByteArrayContent -> content.bytes().decodeToString()
        is OutgoingContent.ReadChannelContent -> content.readFrom().drainToString()
        else -> ""
    }

    private suspend fun ByteReadChannel.drainToString(): String = readBuffer().readByteArray().decodeToString()

    // ------------------------------------------------------------------ auth ---

    /** Issues the one-time code an OAuth redirect would carry for [userId]; redeemed by `grant_type=pkce`. */
    fun issueOAuthCode(userId: String): String = synchronized(lock) {
        "code-$userId-${nextToken++}".also { oauthCodes[it] = userId }
    }

    private fun MockRequestHandleScope.exchangeOAuthCode(request: Request): HttpResponseData {
        val supplied = (Json.parseToJsonElement(request.body) as? JsonObject)?.get("auth_code")?.let { it as? JsonPrimitive }?.contentOrNull
        val userId = supplied?.let { oauthCodes.remove(it) }
            ?: return json("""{"error":"invalid_grant","error_description":"Invalid authorization code"}""", HttpStatusCode.BadRequest)
        return json(newSession(userId))
    }

    private fun MockRequestHandleScope.refresh(request: Request): HttpResponseData {
        val supplied = (Json.parseToJsonElement(request.body) as? JsonObject)?.get("refresh_token")?.let { it as? JsonPrimitive }?.contentOrNull
        val userId = supplied?.let { refreshTokens.remove(it) }
            ?: return json("""{"error":"invalid_grant","error_description":"Invalid Refresh Token"}""", HttpStatusCode.BadRequest)
        return json(newSession(userId))
    }

    /** A new anonymous user has no `entitlement` row, so its token carries no claim — exactly as on the real server. */
    private fun MockRequestHandleScope.signUpAnonymously(): HttpResponseData = json(newSession("anon-${nextUser++}"))

    private fun newSession(userId: String): String {
        val access = accessToken(userId, syncUntil = claimFor(userId), id = "access-$userId-${nextToken++}")
        val refresh = "refresh-$userId-${nextToken++}"
        accessTokens[access] = userId
        refreshTokens[refresh] = userId
        return """{"access_token":"$access","refresh_token":"$refresh","expires_in":3600,"user":{"id":"$userId","is_anonymous":false}}"""
    }

    /**
     * `custom_access_token_hook`: an active grant with no end renders as
     * [SYNC_FOREVER], one that ends in the future as that instant; inactive,
     * expired or missing omits the claim.
     */
    private fun claimFor(userId: String): String? {
        val row = entitlements[userId]?.takeIf { it.active } ?: return null
        val expiresAt = row.expiresAtEpochMs ?: return SYNC_FOREVER
        return if (expiresAt > serverClock()) Instant.ofEpochMilli(expiresAt).truncatedTo(ChronoUnit.SECONDS).toString() else null
    }

    /**
     * `functions/delete-account`: resolves the user from the bearer token (GoTrue's
     * `/auth/v1/user`), then hard-deletes them — every row cascades, the
     * entitlement goes, and their refresh tokens with the sessions. The access
     * token keeps verifying, as a JWT does until it expires; what it addresses
     * is gone.
     */
    private fun MockRequestHandleScope.deleteAccount(request: Request): HttpResponseData {
        if (request.method != "POST") return json("""{"error":"method not allowed"}""", HttpStatusCode.MethodNotAllowed)
        val userId = bearerOf(request)?.let { accessTokens[it] }?.takeUnless { it in deletedUsers }
            ?: return json("""{"error":"invalid session"}""", HttpStatusCode.Unauthorized)
        deletedUsers += userId
        entitlements.remove(userId)
        stores.values.forEach { table -> table.keys.removeAll { it.startsWith("$userId|") } }
        refreshTokens.values.removeAll { it == userId }
        oauthCodes.values.removeAll { it == userId }
        return json("""{"deleted":"$userId"}""")
    }

    private fun bearerOf(request: Request): String? = request.headers.entries.firstOrNull { it.key.equals(HttpHeaders.Authorization, ignoreCase = true) }?.value?.removePrefix("Bearer ")

    /** Whether [token]'s `sync_until` claim is still in the future by the server's clock — the comparison every synced table's policy makes. */
    private fun grantsSync(token: String): Boolean {
        val payload = token.split('.').getOrNull(1) ?: return false
        val claims = runCatching { Json.parseToJsonElement(Base64.getUrlDecoder().decode(payload).decodeToString()) as JsonObject }.getOrNull() ?: return false
        val until = (claims["sync_until"] as? JsonPrimitive)?.contentOrNull ?: return false
        return runCatching { Instant.parse(until).toEpochMilli() > serverClock() }.getOrDefault(false)
    }

    private fun MockRequestHandleScope.entitlement(request: Request, userId: String): HttpResponseData = when (request.method) {
        "GET" -> {
            val row = entitlements[userId]
            val body = if (row == null) {
                "[]"
            } else {
                // PostgREST's timestamptz rendering: fractional seconds and an explicit offset.
                val expires = row.expiresAtEpochMs?.let { "\"" + Instant.ofEpochMilli(it).atOffset(ZoneOffset.UTC).format(POSTGREST_TIMESTAMP) + "\"" } ?: "null"
                """[{"active":${row.active},"expires_at":$expires}]"""
            }
            json(body)
        }

        // No client insert/update/delete policy, and only `select` granted.
        else -> json(pgError("42501", "permission denied for table entitlement"), HttpStatusCode.Forbidden)
    }

    // ------------------------------------------------------------------ rest ---

    private fun MockRequestHandleScope.rest(request: Request): HttpResponseData {
        val table = request.table!!
        if (table != ENTITLEMENT && (table !in SCHEMAS || table in missingTables)) return json(pgError("PGRST205", "Could not find the table 'public.$table'"), HttpStatusCode.NotFound)
        if (request.headers.keys.none { it.equals("apikey", ignoreCase = true) }) {
            return json(pgError("PGRST301", "No API key found in request"), HttpStatusCode.Unauthorized)
        }
        val bearer = bearerOf(request)
        val userId = bearer?.let { accessTokens[it] } ?: return json(pgError("PGRST301", "JWT expired"), HttpStatusCode.Unauthorized)
        if (table == ENTITLEMENT) return entitlement(request, userId)
        val schema = SCHEMAS.getValue(table)
        // `(auth.jwt()->>'sync_until')::timestamptz > now()` in every synced
        // table's `using` and `with check` (20261126000100): without it a write
        // is an RLS refusal and a read matches no rows — a silent `200 []`.
        if (!grantsSync(bearer)) {
            return when (request.method) {
                "GET", "PATCH" -> json("[]")
                else -> json(pgError("42501", "new row violates row-level security policy for table \"$table\""), HttpStatusCode.Forbidden)
            }
        }
        if (userId in deletedUsers && request.method == "POST") {
            return json(pgError("23503", "insert or update on table \"$table\" violates foreign key constraint \"${table}_user_id_fkey\""), HttpStatusCode.Conflict)
        }
        return when (request.method) {
            "POST" -> {
                val merge = request.headers.entries.any { it.key.equals("Prefer", ignoreCase = true) && "resolution=merge-duplicates" in it.value }
                val rows = runCatching { request.rows }.getOrElse { return json(pgError("PGRST102", "Empty or invalid json"), HttpStatusCode.BadRequest) }
                val failure = upsert(schema, userId, rows, merge)
                when {
                    failure == null -> respond("", HttpStatusCode.NoContent)

                    // PostgREST answers a unique violation with 409, every other failure here with 400.
                    "\"23505\"" in failure -> json(failure, HttpStatusCode.Conflict)

                    else -> json(failure, HttpStatusCode.BadRequest)
                }
            }

            "PATCH" -> patch(schema, userId, request)

            "GET" -> json(select(schema, userId, request.query).toString())

            else -> json(pgError("PGRST117", "Unsupported HTTP method: ${request.method}"), HttpStatusCode.MethodNotAllowed)
        }
    }

    /**
     * The upsert path, mirroring what PostgREST issues and what the triggers
     * then do. Returns an error body, or null on success. All-or-nothing:
     * one bad row rejects the whole request, as a single SQL statement does.
     */
    private fun upsert(schema: TableSchema, userId: String, rows: List<JsonObject>, merge: Boolean): String? {
        val union = LinkedHashSet<String>().apply { rows.forEach { addAll(it.keys) } }
        union.firstOrNull { it !in schema.columns }?.let { return pgError("PGRST204", "Could not find the '$it' column of '${schema.name}' in the schema cache") }
        for (row in rows) {
            for ((name, value) in row) schema.columns.getValue(name).typeError(value)?.let { return pgError("22P02", "column \"$name\": $it") }
        }
        val stored = store(schema.name)
        // Written to an overlay and committed at the end, so a rejected row leaves the table untouched.
        val overlay = mutableMapOf<String, MutableMap<String, JsonElement>>()
        var seq = nextSeq
        for (row in rows) {
            // json_populate_recordset: a key in the union but missing from this object is NULL, not "absent".
            val payload = union.associateWith { row[it] ?: JsonNull }
            val keyParts = schema.key.map { (payload[it] as? JsonPrimitive)?.contentOrNull }
            if (keyParts.any { it == null }) return pgError("23502", "null value in a primary key column of \"${schema.name}\"")
            val storeKey = "$userId|${keyParts.joinToString("|")}"

            // BEFORE INSERT trigger: fires for every proposed row, conflict or not, and draws from the sequence.
            val proposed = LinkedHashMap<String, JsonElement>()
            for ((name, column) in schema.columns) {
                proposed[name] = if (name in union) payload.getValue(name) else column.default ?: JsonNull
            }
            proposed["user_id"] = JsonPrimitive(userId)
            proposed[SERVER_SEQ] = JsonPrimitive(seq++)
            clamp(proposed)

            if (storeKey in overlay) return pgError("21000", "ON CONFLICT DO UPDATE command cannot affect row a second time")
            val existing = stored[storeKey]
            if (existing == null) {
                schema.notNullViolation(proposed)?.let { return pgError("23502", it) }
                if (schema.name == EPISODE_PLAY) keepMarkedPlayLive(proposed)
                overlay[storeKey] = proposed
            } else {
                if (!merge) return pgError("23505", "duplicate key value violates unique constraint \"${schema.name}_pkey\"")
                // ON CONFLICT DO UPDATE SET c = EXCLUDED.c, for the union's non-key columns only.
                val candidate = existing.toMutableMap()
                for (name in union) if (name !in schema.key) candidate[name] = proposed.getValue(name)
                schema.notNullViolation(candidate)?.let { return pgError("23502", it) }
                val (kept, next) = updateTrigger(schema, existing, candidate, seq)
                overlay[storeKey] = kept
                seq = next
            }
        }
        nextSeq = seq
        stored.putAll(overlay)
        return null
    }

    /**
     * BEFORE UPDATE triggers, for an upsert's conflict and a PATCH alike: `collection_entry_genre_ids_keep` first (by
     * name), so an empty `genre_ids` never replaces a stored one; then clamp, then discard a strictly older write,
     * keeping the old row and its seq. The Muted Genres marker keeps the earliest choice instead, as
     * `discard_later_choice()` does (#813).
     */
    private fun updateTrigger(
        schema: TableSchema,
        existing: MutableMap<String, JsonElement>,
        candidate: MutableMap<String, JsonElement>,
        seq: Long,
    ): Pair<MutableMap<String, JsonElement>, Long> {
        val storedIds = existing[GENRE_IDS]
        if (schema.name == COLLECTION_ENTRY && candidate[GENRE_IDS] == JsonPrimitive("") && storedIds != null) candidate[GENRE_IDS] = storedIds
        clamp(candidate)
        return when (schema.name) {
            EPISODE_PLAY -> episodePlayUpdate(existing, candidate, seq)
            MUTED_GENRE_CHOICE -> if (laterChoice(candidate, existing)) existing to seq else keepChoice(candidate, seq)
            else -> discardStaleWrite(existing, candidate, seq)
        }
    }

    /**
     * `PATCH /rest/v1/<table>?<filters>` with `Prefer: return=representation`: `UPDATE ... SET <body's columns>
     * WHERE <filters>`, over this user's rows only. Answers the rows as the update left them, `[]` when the
     * filters matched none. Only the update trigger fires, so each updated row draws one `server_seq`.
     */
    private fun MockRequestHandleScope.patch(schema: TableSchema, userId: String, request: Request): HttpResponseData {
        val body = runCatching { request.rows.single() }.getOrElse { return json(pgError("PGRST102", "Empty or invalid json"), HttpStatusCode.BadRequest) }
        body.keys.firstOrNull { it !in schema.columns }?.let { return json(pgError("PGRST204", "Could not find the '$it' column of '${schema.name}' in the schema cache"), HttpStatusCode.BadRequest) }
        for ((name, value) in body) schema.columns.getValue(name).typeError(value)?.let { return json(pgError("22P02", "column \"$name\": $it"), HttpStatusCode.BadRequest) }
        val stored = store(schema.name)
        val matched = stored.filter { (key, row) ->
            key.startsWith("$userId|") && request.query.all { (name, expression) -> name in RESERVED_PARAMETERS || matches(row[name] ?: JsonNull, expression) }
        }
        val updated = mutableMapOf<String, MutableMap<String, JsonElement>>()
        var seq = nextSeq
        for ((key, existing) in matched) {
            val candidate = existing.toMutableMap()
            for ((name, value) in body) if (name !in schema.key) candidate[name] = value
            schema.notNullViolation(candidate)?.let { return json(pgError("23502", it), HttpStatusCode.BadRequest) }
            val (kept, next) = updateTrigger(schema, existing, candidate, seq)
            updated[key] = kept
            seq = next
        }
        nextSeq = seq
        stored.putAll(updated)
        return json(JsonArray(updated.values.map { JsonObject(it) }).toString())
    }

    /** `discard_stale_write()`, after the clamp: a strictly older write leaves the old row and its seq. */
    private fun discardStaleWrite(
        existing: MutableMap<String, JsonElement>,
        candidate: MutableMap<String, JsonElement>,
        seq: Long,
    ): Pair<MutableMap<String, JsonElement>, Long> {
        if (candidate.updatedAt() < existing.updatedAt()) return existing to seq
        candidate[SERVER_SEQ] = JsonPrimitive(seq)
        return candidate to seq + 1
    }

    /**
     * `discard_stale_episode_play_write()` (20261222000000, #1680, #1709), after the clamp: what an update leaves stored,
     * and the next free seq. The mark is only ever set, even by a stale write; the merge never deletes a marked viewing,
     * and a marked write puts back one it deleted; the merge never overrides a removal by the person.
     */
    private fun episodePlayUpdate(
        existing: MutableMap<String, JsonElement>,
        candidate: MutableMap<String, JsonElement>,
        seq: Long,
    ): Pair<MutableMap<String, JsonElement>, Long> {
        val newMark = candidate.flag(REWATCH)
        // A removal by the person, or an inferred one no write involved has marked: the merge does not override either.
        val oldFinalTombstone = existing.flag(DELETED) &&
            (!existing.flag(MERGED) || (existing.removedAt() != null && !existing.flag(REWATCH) && !newMark))
        if (candidate.updatedAt() < existing.updatedAt()) return episodePlayStaleWrite(existing, candidate, seq)
        if (oldFinalTombstone && candidate.flag(MERGED)) {
            val kept = existing.toMutableMap()
            kept[REWATCH] = JsonPrimitive(existing.flag(REWATCH) || newMark)
            kept[SERVER_SEQ] = JsonPrimitive(seq)
            return kept to seq + 1
        }
        candidate[REWATCH] = JsonPrimitive(existing.flag(REWATCH) || newMark)
        keepMarkedPlayLive(candidate)
        candidate[SERVER_SEQ] = JsonPrimitive(seq)
        return candidate to seq + 1
    }

    /** [episodePlayUpdate]'s stale branch: the stored row, changed only where the person or the mark outranks the merge. */
    private fun episodePlayStaleWrite(
        existing: MutableMap<String, JsonElement>,
        candidate: MutableMap<String, JsonElement>,
        seq: Long,
    ): Pair<MutableMap<String, JsonElement>, Long> {
        val oldMergeTombstone = existing.flag(DELETED) && existing.flag(MERGED)
        val newMark = candidate.flag(REWATCH)
        // The person's removal, or an inferred one (#1709): either outranks a write the merge made, whatever its stamp.
        val personRemoval = candidate.flag(DELETED) &&
            (!candidate.flag(MERGED) || (candidate.removedAt() != null && !newMark && !existing.flag(REWATCH)))
        val kept = existing.toMutableMap()
        when {
            existing.flag(MERGED) && personRemoval -> {
                kept[DELETED] = JsonPrimitive(true)
                kept[MERGED] = JsonPrimitive(candidate.flag(MERGED))
                kept[REWATCH] = JsonPrimitive(existing.flag(REWATCH) || newMark)
                kept[REMOVED_AT] = JsonPrimitive(candidate.removedAt() ?: candidate.updatedAt())
            }

            newMark && (!existing.flag(REWATCH) || oldMergeTombstone) -> {
                kept[REWATCH] = JsonPrimitive(true)
                if (oldMergeTombstone) {
                    kept[DELETED] = JsonPrimitive(false)
                    kept[MERGED] = JsonPrimitive(candidate.flag(MERGED) && !candidate.flag(DELETED))
                    kept[REMOVED_AT] = JsonNull
                }
            }

            else -> return existing to seq
        }
        kept[SERVER_SEQ] = JsonPrimitive(seq)
        return kept to seq + 1
    }

    /** The merge never deletes a marked viewing: its tombstone on one leaves the row live (#1709). A live row carries no removal time. */
    private fun keepMarkedPlayLive(row: MutableMap<String, JsonElement>) {
        if (row.flag(DELETED) && row.flag(MERGED) && row.flag(REWATCH)) {
            row[DELETED] = JsonPrimitive(false)
            row[MERGED] = JsonPrimitive(false)
        }
        if (!row.flag(DELETED)) row[REMOVED_AT] = JsonNull
    }

    private fun Map<String, JsonElement>.removedAt(): Long? = (get(REMOVED_AT) as? JsonPrimitive)?.longOrNull

    private fun Map<String, JsonElement>.flag(name: String): Boolean = (get(name) as? JsonPrimitive)?.booleanOrNull == true

    private fun keepChoice(candidate: MutableMap<String, JsonElement>, seq: Long): Pair<MutableMap<String, JsonElement>, Long> {
        candidate[SERVER_SEQ] = JsonPrimitive(seq)
        return candidate to seq + 1
    }

    /** `discard_later_choice()` (#813): true when [candidate] is the later marker, so the stored one stays. */
    private fun laterChoice(candidate: Map<String, JsonElement>, existing: Map<String, JsonElement>): Boolean {
        val stamp = choiceKey(candidate.updatedAt())
        val storedStamp = choiceKey(existing.updatedAt())
        if (stamp != storedStamp) return stamp > storedStamp
        val defaults = (candidate.getValue(DEFAULTS_AT_CHOICE) as JsonPrimitive).content.encodeToByteArray()
        val stored = (existing.getValue(DEFAULTS_AT_CHOICE) as JsonPrimitive).content.encodeToByteArray()
        for (i in 0 until minOf(defaults.size, stored.size)) {
            val diff = (defaults[i].toInt() and 0xFF) - (stored[i].toInt() and 0xFF)
            if (diff != 0) return diff > 0
        }
        return defaults.size > stored.size
    }

    /** A legacy conversion's stamp `0` is undated, so it sorts after every real stamp (ADR 0036, #813). */
    private fun choiceKey(stamp: Long): Long = if (stamp == 0L) Long.MAX_VALUE else stamp

    private fun clamp(row: MutableMap<String, JsonElement>) {
        // episode_play (#1709 r8): a removal by the person that names no removal time takes its stamp as that time
        // before the clamp can lower the stamp; a merge tombstone keeps none.
        val personRemoval = row.flag(DELETED) && !row.flag(MERGED)
        if (REMOVED_AT in row && personRemoval && row.removedAt() == null) row[REMOVED_AT] = JsonPrimitive(row.updatedAt())
        if (!clampFutureTimestamps) return
        val ceiling = serverClock() + clampSlackMs
        if (row.updatedAt() > ceiling) row[UPDATED_AT] = JsonPrimitive(ceiling)
        // episode_play's removal time (#1709 r6): bounded by the ceiling or the merge window past the viewing, whichever is later.
        val removedAt = row.removedAt() ?: return
        val watchedAt = (row[WATCHED_AT] as? JsonPrimitive)?.longOrNull ?: return
        val bound = maxOf(ceiling, watchedAt + MERGE_WINDOW_MS)
        if (removedAt > bound) row[REMOVED_AT] = JsonPrimitive(bound)
    }

    private fun Map<String, JsonElement>.updatedAt(): Long = (getValue(UPDATED_AT) as JsonPrimitive).longOrNull ?: error("$UPDATED_AT is not a number")

    private fun select(schema: TableSchema, userId: String, query: Map<String, String>): JsonArray {
        var rows: List<Map<String, JsonElement>> = store(schema.name).filterKeys { it.startsWith("$userId|") }.toSortedMap().values.toList()
        for ((name, expression) in query) {
            if (name in RESERVED_PARAMETERS) continue
            rows = rows.filter { row -> matches(row[name] ?: JsonNull, expression) }
        }
        query["order"]?.let { order ->
            val comparator = order.split(',').map { term ->
                val (column, direction) = term.split('.').let { it[0] to (it.getOrNull(1) ?: "asc") }
                Comparator<Map<String, JsonElement>> { a, b -> compareValues(a[column], b[column]) }.let { if (direction == "desc") it.reversed() else it }
            }.reduce { first, second -> first.then(second) }
            rows = rows.sortedWith(comparator)
        }
        val offset = query["offset"]?.toInt() ?: 0
        val limit = minOf(query["limit"]?.toInt() ?: Int.MAX_VALUE, maxRows)
        return JsonArray(rows.drop(offset).take(limit).map { JsonObject(it) })
    }

    private fun matches(value: JsonElement, expression: String): Boolean {
        val (operator, operand) = expression.split('.', limit = 2).let { it[0] to it.getOrElse(1) { "" } }
        val comparison = compareValues(value, operand.toLongOrNull()?.let { JsonPrimitive(it) } ?: JsonPrimitive(operand))
        return when (operator) {
            "eq" -> comparison == 0
            "neq" -> comparison != 0
            "gt" -> comparison > 0
            "gte" -> comparison >= 0
            "lt" -> comparison < 0
            "lte" -> comparison <= 0
            else -> error("unsupported operator $operator")
        }
    }

    private fun compareValues(a: JsonElement?, b: JsonElement?): Int {
        val left = a as? JsonPrimitive
        val right = b as? JsonPrimitive
        val leftNumber = left?.longOrNull
        val rightNumber = right?.longOrNull
        return if (leftNumber != null && rightNumber != null) leftNumber.compareTo(rightNumber) else (left?.contentOrNull ?: "").compareTo(right?.contentOrNull ?: "")
    }

    private fun store(table: String): MutableMap<String, MutableMap<String, JsonElement>> = stores.getOrPut(table) { mutableMapOf() }

    private fun schemaOf(table: String): TableSchema = SCHEMAS[table] ?: error("no such table $table")

    private fun pgError(code: String, message: String): String = buildJsonObject {
        put("code", code)
        put("message", message)
    }.toString()

    // ---------------------------------------------------------------- schema ---

    private enum class Type { TEXT, INTEGER, BOOLEAN }

    private class Column(val type: Type, val nullable: Boolean = false, val default: JsonElement? = null) {
        fun typeError(value: JsonElement): String? {
            if (value is JsonNull) return null
            val primitive = value as? JsonPrimitive ?: return "expected a scalar"
            return when (type) {
                Type.TEXT -> if (primitive.isString) null else "expected text, got ${primitive.content}"
                Type.INTEGER -> if (!primitive.isString && primitive.longOrNull != null) null else "expected an integer, got ${primitive.content}"
                Type.BOOLEAN -> if (!primitive.isString && runCatching { primitive.boolean }.isSuccess) null else "expected a boolean, got ${primitive.content}"
            }
        }
    }

    private class TableSchema(val name: String, val key: List<String>, val columns: Map<String, Column>) {
        /** Every NOT NULL column must hold a value, and `user_id` and `server_seq` always do. */
        fun notNullViolation(row: Map<String, JsonElement>): String? = columns.entries
            .firstOrNull { (column, spec) -> !spec.nullable && (row[column] ?: JsonNull) is JsonNull }
            ?.let { "null value in column \"${it.key}\" of relation \"$name\" violates not-null constraint" }
    }

    companion object {
        /** The claim the token hook stamps for an active grant with no end date. */
        const val SYNC_FOREVER = "9999-12-31T23:59:59Z"

        /**
         * A JWT-shaped access token for [userId], carrying [syncUntil] as its
         * `sync_until` claim (omitted when null) — the shape Supabase hands out
         * since ADR 0019. Unsigned: the client reads the payload without
         * verifying it, and this server recognises tokens by the registry, not
         * the signature. [id] keeps two tokens for one user distinct.
         */
        fun accessToken(userId: String, syncUntil: String? = SYNC_FOREVER, id: String = "access-$userId"): String {
            val payload = buildJsonObject {
                put("sub", userId)
                put("jti", id)
                put("role", "authenticated")
                if (syncUntil != null) put("sync_until", syncUntil)
            }.toString()
            val encoder = Base64.getUrlEncoder().withoutPadding()
            return "${encoder.encodeToString("""{"alg":"none","typ":"JWT"}""".toByteArray())}.${encoder.encodeToString(payload.toByteArray())}.fake"
        }

        private const val ENTITLEMENT = "entitlement"
        private val POSTGREST_TIMESTAMP: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSSxxx")
        private const val UPDATED_AT = "updated_at_epoch_ms"
        private const val DEFAULTS_AT_CHOICE = "defaults_at_choice"
        private const val MUTED_GENRE_CHOICE = "muted_genre_choice"
        private const val SERVER_SEQ = "server_seq"
        private const val REWATCH = "rewatch"
        private const val MERGED = "merged"
        private const val REMOVED_AT = "removed_at_epoch_ms"
        private const val WATCHED_AT = "watched_at_epoch_ms"

        /** The clients' merge window (`RemoteApplier.MERGE_WINDOW_MS`), which the server's removal-time bound repeats. */
        private const val MERGE_WINDOW_MS = 5 * 60 * 1000L
        private const val DELETED = "deleted"
        private const val EPISODE_PLAY = "episode_play"
        private const val GENRE_IDS = "genre_ids"
        private const val COLLECTION_ENTRY = "collection_entry"
        private val RESERVED_PARAMETERS = setOf("select", "order", "limit", "offset")

        private val text = Column(Type.TEXT)
        private val nullableText = Column(Type.TEXT, nullable = true)
        private val integer = Column(Type.INTEGER)
        private val nullableInteger = Column(Type.INTEGER, nullable = true)
        private fun integerDefault(value: Long) = Column(Type.INTEGER, default = JsonPrimitive(value))
        private fun booleanDefault(value: Boolean) = Column(Type.BOOLEAN, default = JsonPrimitive(value))
        private val nullableBoolean = Column(Type.BOOLEAN, nullable = true)
        private fun textDefault(value: String) = Column(Type.TEXT, default = JsonPrimitive(value))

        /** Mirrors `supabase/migrations/` — the sync schema plus everything later migrations added. Keep them in step. */
        private val SCHEMAS: Map<String, TableSchema> = listOf(
            TableSchema(
                "collection_entry",
                listOf("media_id"),
                linkedMapOf(
                    "media_id" to text,
                    "media_type" to text,
                    "title" to text,
                    "poster_url" to nullableText,
                    "release_year" to nullableInteger,
                    "production_status" to text,
                    "total_episodes" to integerDefault(0),
                    "aired_episodes" to integerDefault(0),
                    "favorite" to booleanDefault(false),
                    "genres" to textDefault(""),
                    "runtime_minutes" to nullableInteger,
                    "added_at_epoch_ms" to integer,
                    UPDATED_AT to integer,
                    "deleted" to booleanDefault(false),
                    "rating" to nullableInteger,
                    "note" to nullableText,
                    // EPIC 41 (ADR 0022). `revisit_willingness` is nullable and
                    // its null is meaningful — "never answered", not "no" — so
                    // it is one of the columns the push must send explicitly.
                    "revisit_willingness" to nullableBoolean,
                    "cowatch_pinned" to booleanDefault(false),
                    // #565 (20261205000000). An empty value never replaces a stored one: see `keep_stored_genre_ids`.
                    "genre_ids" to textDefault(""),
                ),
            ),
            TableSchema(
                "episode_progress",
                listOf("episode_id"),
                linkedMapOf(
                    "episode_id" to text,
                    "media_id" to text,
                    "season_number" to integer,
                    "episode_number" to integer,
                    "seen" to booleanDefault(false),
                    UPDATED_AT to integer,
                ),
            ),
            TableSchema(
                "media_list",
                listOf("id"),
                linkedMapOf(
                    "id" to text,
                    "name" to text,
                    "created_at_epoch_ms" to integer,
                    UPDATED_AT to integer,
                    "deleted" to booleanDefault(false),
                ),
            ),
            TableSchema(
                "list_entry",
                listOf("list_id", "media_id"),
                linkedMapOf(
                    "list_id" to text,
                    "media_id" to text,
                    "added_at_epoch_ms" to integer,
                    UPDATED_AT to integer,
                    "deleted" to booleanDefault(false),
                ),
            ),
            TableSchema(
                "triage_decision",
                listOf("media_id"),
                linkedMapOf(
                    "media_id" to text,
                    "media_type" to text,
                    "verdict" to text,
                    "title" to text,
                    "poster_url" to nullableText,
                    "decided_at_epoch_ms" to integer,
                    "resolved" to booleanDefault(true),
                    UPDATED_AT to integer,
                    "deleted" to booleanDefault(false),
                    // #767. Defaulted server-side, so a push from a build that predates the column
                    // leaves an existing row's claim alone, the way PostgREST treats an absent key.
                    "created_entry" to booleanDefault(true),
                    // #902 and #790. Both defaulted server-side, for the same reason as created_entry.
                    "entry_added_at_epoch_ms" to nullableInteger,
                    "ticked_episode_ids" to textDefault(""),
                ),
            ),
            // EPIC 42 (ADR 0023). `year`, `poster_url` and `overview` are all
            // nullable, so they are among the columns a push must send
            // explicitly — PostgREST's merge-duplicates upsert never writes a
            // key that is absent from every object in the body.
            TableSchema(
                "triage_snooze",
                listOf("media_id"),
                linkedMapOf(
                    "media_id" to text,
                    "media_type" to text,
                    "title" to text,
                    "year" to nullableInteger,
                    "poster_url" to nullableText,
                    "overview" to nullableText,
                    "snoozed_at_epoch_ms" to integer,
                    "due_at_epoch_day" to integer,
                    UPDATED_AT to integer,
                    "deleted" to booleanDefault(false),
                ),
            ),
            // EPIC 51 (#402). `kind`, `value` and `label` are NOT NULL and always sent, so
            // the fake needs no nullable column. One row per item, keyed by the derived `id`.
            TableSchema(
                "taste_profile",
                listOf("id"),
                linkedMapOf(
                    "id" to text,
                    "kind" to text,
                    "value" to text,
                    "label" to text,
                    UPDATED_AT to integer,
                    "deleted" to booleanDefault(false),
                ),
            ),
            // EPIC 51 / ADR 0036 (#643). The Display Preferences group: one row per account, so the key is
            // empty and the stored key is the user id alone. Every member is NOT NULL and always sent, so no
            // member has a default, and a push that omitted one would be refused, as PostgREST refuses it.
            TableSchema(
                "display_preferences",
                emptyList(),
                linkedMapOf(
                    "theme" to text,
                    "language" to text,
                    "region" to text,
                    "animations_enabled" to Column(Type.BOOLEAN),
                    "triage_deck_animations" to Column(Type.BOOLEAN),
                    "tick_animations" to Column(Type.BOOLEAN),
                    "triage_control_scheme" to text,
                    "triage_snooze_period" to text,
                    "triage_snooze_placement" to text,
                    "muted_genres_in_search" to Column(Type.BOOLEAN),
                    UPDATED_AT to integer,
                ),
            ),
            // EPIC 51 / ADR 0036 (#644). The Muted Genres marker, one row per account: no key columns, and no
            // `deleted`, as the marker is never removed.
            TableSchema(
                "muted_genre_choice",
                emptyList(),
                linkedMapOf(
                    "defaults_at_choice" to text,
                    UPDATED_AT to integer,
                ),
            ),
            // The decisions, keyed by media type and TMDB genre id. `deleted` defaults to false, as the migration's
            // `deleted boolean not null default false` does: a row that omits it is a live decision.
            TableSchema(
                "muted_genre",
                listOf("media_type", "genre_id"),
                linkedMapOf(
                    "media_type" to text,
                    "genre_id" to integer,
                    "name" to text,
                    "deleted" to booleanDefault(false),
                    UPDATED_AT to integer,
                ),
            ),
            TableSchema(
                "episode_play",
                listOf("id"),
                linkedMapOf(
                    "id" to text,
                    "episode_id" to text,
                    "media_id" to text,
                    "watched_at_epoch_ms" to integer,
                    UPDATED_AT to integer,
                    "deleted" to booleanDefault(false),
                    // #1680 (20261222000000). Never cleared once set: see `discard_stale_episode_play_write()`.
                    REWATCH to booleanDefault(false),
                    // #1709 (same migration): the merge wrote this state, not the person; see `episodePlayUpdate`.
                    MERGED to booleanDefault(false),
                    // #1709 (same migration): when the person removed it; on a merged tombstone, an inferred removal.
                    REMOVED_AT to nullableInteger,
                ),
            ),
        ).associateBy { it.name }
    }
}
