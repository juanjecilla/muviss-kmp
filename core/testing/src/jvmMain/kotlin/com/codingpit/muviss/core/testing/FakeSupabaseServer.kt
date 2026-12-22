package com.codingpit.muviss.core.testing

import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.Headers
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
import java.util.Locale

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
 *   client that omits nulls can never clear a column.
 * - **The last-write-wins trigger** (`discard_stale_write()` in
 *   `supabase/migrations`): an update whose `updated_at_epoch_ms` is strictly
 *   older than the stored row's is discarded and the old row — including its
 *   `server_seq` — is kept, and the response is still 2xx.
 * - **The future-timestamp clamp**: an incoming `updated_at_epoch_ms` is
 *   capped at server-now plus [clampSlackMs] before the comparison.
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
 * - **Co-watch's addressed rows** (`cowatch_link`, `cowatch_pool_entry`, ADR 0022, #1243): a row is written only as its
 *   author (`user_id`; anything else is `42501` / `403`) and read by its author and its `recipient_id`. Deleting an
 *   account cascades to the rows it authored and to the rows addressed to it, with no tombstone, which is what a
 *   complete pull has to reconcile (#1341). A row addressed to it afterwards is `409` / `23503`, and a link addressed to
 *   its own author is `400` / `23514`. The same `sync_until` gate applies as to every synced table.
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

        val isUpsert: Boolean get() = method == "POST" && table != null
        val isSelect: Boolean get() = method == "GET" && table != null

        /** The rows of an upsert body, parsed. Empty for a request that carried none. */
        val rows: List<JsonObject>
            get() = if (body.isBlank()) emptyList() else (Json.parseToJsonElement(body) as JsonArray).map { it as JsonObject }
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
    val engine: MockEngine = MockEngine { request -> handle(request).withServerDate() }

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

    /**
     * Every answer carries the server's clock in its `Date` header, as Supabase's do (#1236): a client that reads it
     * learns the server's time, which can run ahead of the device's.
     */
    private fun HttpResponseData.withServerDate(): HttpResponseData = HttpResponseData(
        statusCode = statusCode,
        requestTime = requestTime,
        headers = Headers.build {
            appendAll(headers)
            set(HttpHeaders.Date, SERVER_DATE_FORMAT.format(Instant.ofEpochMilli(serverClock())))
        },
        version = version,
        body = body,
        callContext = callContext,
    )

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
        val userId = bearerOf(request)?.let { accessTokens[it] }
            ?: return json("""{"error":"invalid session"}""", HttpStatusCode.Unauthorized)
        // A live token whose user is already gone: an earlier call deleted it (#1242). 410, not 401, so the client erases.
        if (userId in deletedUsers) return json("""{"error":"account already deleted"}""", HttpStatusCode.Gone)
        deletedUsers += userId
        entitlements.remove(userId)
        stores.forEach { (name, table) ->
            table.keys.removeAll { it.startsWith("$userId|") }
            // ON DELETE CASCADE on `recipient_id` as well: a row addressed to the deleted account goes too, with no tombstone (#1341).
            if (SCHEMAS[name]?.addressed == true) table.entries.removeAll { it.value.textOf("recipient_id") == userId }
        }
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
        if (table != ENTITLEMENT && table !in SCHEMAS) return json(pgError("PGRST205", "Could not find the table 'public.$table'"), HttpStatusCode.NotFound)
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
                "GET" -> json("[]")
                else -> json(pgError("42501", "new row violates row-level security policy for table \"$table\""), HttpStatusCode.Forbidden)
            }
        }
        if (userId in deletedUsers && request.method == "POST") {
            return json(pgError("23503", "insert or update on table \"$table\" violates foreign key constraint \"${table}_user_id_fkey\""), HttpStatusCode.Conflict)
        }
        if (schema.addressed && request.method == "POST") {
            // `with check (auth.uid() = user_id)`: a row may only be written as its author. An absent user_id takes the
            // column default, so only a row that names somebody else is refused.
            val forged = (runCatching { request.rows }.getOrDefault(emptyList())).any { row -> row["user_id"]?.let { (it as? JsonPrimitive)?.contentOrNull != userId } == true }
            if (forged) return json(pgError("42501", "new row violates row-level security policy for table \"$table\""), HttpStatusCode.Forbidden)
            // `recipient_id references auth.users(id)`: one row addressed to a deleted account refuses the whole statement.
            val orphaned = (runCatching { request.rows }.getOrDefault(emptyList())).any { row -> (row["recipient_id"] as? JsonPrimitive)?.contentOrNull in deletedUsers }
            if (orphaned) {
                return json(pgError("23503", "insert or update on table \"$table\" violates foreign key constraint \"${table}_recipient_id_fkey\""), HttpStatusCode.Conflict)
            }
            // `cowatch_link_not_self`. Only the link has it: a pool row addressed to its author is accepted.
            val toSelf = table == "cowatch_link" && (runCatching { request.rows }.getOrDefault(emptyList())).any { row -> (row["recipient_id"] as? JsonPrimitive)?.contentOrNull == userId }
            if (toSelf) return json(pgError("23514", "new row for relation \"cowatch_link\" violates check constraint \"cowatch_link_not_self\""), HttpStatusCode.BadRequest)
        }
        return when (request.method) {
            "POST" -> {
                val merge = request.headers.entries.any { it.key.equals("Prefer", ignoreCase = true) && "resolution=merge-duplicates" in it.value }
                val rows = runCatching { request.rows }.getOrElse { return json(pgError("PGRST102", "Empty or invalid json"), HttpStatusCode.BadRequest) }
                val failure = upsert(schema, userId, rows, merge)
                if (failure == null) respond("", HttpStatusCode.NoContent) else json(failure, HttpStatusCode.BadRequest)
            }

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
                overlay[storeKey] = proposed
            } else {
                if (!merge) return pgError("23505", "duplicate key value violates unique constraint \"${schema.name}_pkey\"")
                // ON CONFLICT DO UPDATE SET c = EXCLUDED.c, for the union's non-key columns only.
                val candidate = existing.toMutableMap()
                for (name in union) if (name !in schema.key) candidate[name] = proposed.getValue(name)
                schema.notNullViolation(candidate)?.let { return pgError("23502", it) }
                // BEFORE UPDATE trigger: clamp, then discard a strictly older write, keeping the old row and its seq.
                clamp(candidate)
                if (candidate.updatedAt() < existing.updatedAt()) {
                    overlay[storeKey] = existing
                    continue
                }
                candidate[SERVER_SEQ] = JsonPrimitive(seq++)
                overlay[storeKey] = candidate
            }
        }
        nextSeq = seq
        stored.putAll(overlay)
        return null
    }

    private fun clamp(row: MutableMap<String, JsonElement>) {
        if (!clampFutureTimestamps) return
        val ceiling = serverClock() + clampSlackMs
        if (row.updatedAt() > ceiling) row[UPDATED_AT] = JsonPrimitive(ceiling)
    }

    private fun Map<String, JsonElement>.updatedAt(): Long = (getValue(UPDATED_AT) as JsonPrimitive).longOrNull ?: error("$UPDATED_AT is not a number")

    /**
     * The rows [userId] may read. An owned table shows the account's own rows. An addressed table shows the rows
     * the account wrote and the rows addressed to it: the read half of `using (auth.uid() = user_id or auth.uid() = recipient_id)`.
     */
    private fun visibleRows(schema: TableSchema, userId: String): List<Map<String, JsonElement>> = store(schema.name)
        .filter { (key, row) -> if (schema.addressed) row.textOf("user_id") == userId || row.textOf("recipient_id") == userId else key.startsWith("$userId|") }
        .toSortedMap().values.toList()

    private fun Map<String, JsonElement>.textOf(column: String): String? = (this[column] as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun select(schema: TableSchema, userId: String, query: Map<String, String>): JsonArray {
        var rows: List<Map<String, JsonElement>> = visibleRows(schema, userId)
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

    private class TableSchema(
        val name: String,
        val key: List<String>,
        val columns: Map<String, Column>,
        /** Co-watch's "author and addressee" policy: read by `user_id` or `recipient_id`, written by `user_id` alone. */
        val addressed: Boolean = false,
    ) {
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

        /** RFC 9110 IMF-fixdate, the form of the `Date` header. */
        private val SERVER_DATE_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US).withZone(ZoneOffset.UTC)
        private const val UPDATED_AT = "updated_at_epoch_ms"
        private const val SERVER_SEQ = "server_seq"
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
                ),
            ),
            // EPIC 41 (ADR 0022, #1243). Addressed rows: the author writes, and the author and the addressee read
            // (`20261017000000_cowatch_addressee_reads_only.sql`). `user_id` is the author, `recipient_id` the addressee.
            TableSchema(
                "cowatch_link",
                listOf("recipient_id"),
                linkedMapOf(
                    "user_id" to text,
                    "recipient_id" to text,
                    "state" to text,
                    "nonce" to text,
                    "created_at_epoch_ms" to integer,
                    UPDATED_AT to integer,
                    "deleted" to booleanDefault(false),
                ),
                addressed = true,
            ),
            TableSchema(
                "cowatch_pool_entry",
                listOf("recipient_id", "media_id"),
                linkedMapOf(
                    "user_id" to text,
                    "recipient_id" to text,
                    "media_id" to text,
                    "media_type" to text,
                    "title" to text,
                    "poster_url" to nullableText,
                    "genres" to textDefault(""),
                    "runtime_minutes" to nullableInteger,
                    "started" to booleanDefault(false),
                    "seen" to booleanDefault(false),
                    "pinned" to booleanDefault(false),
                    UPDATED_AT to integer,
                    "deleted" to booleanDefault(false),
                    // Defaulted server-side (20260929000000), so a push from a build without the column is not refused.
                    "flatrate_provider_ids" to textDefault(""),
                ),
                addressed = true,
            ),
        ).associateBy { it.name }
    }
}
