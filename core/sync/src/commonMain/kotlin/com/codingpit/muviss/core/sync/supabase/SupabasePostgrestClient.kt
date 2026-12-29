package com.codingpit.muviss.core.sync.supabase

import io.ktor.client.HttpClient
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.patch
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.content.TextContent
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

/** A `public.entitlement` row as its owner may read it. `expires_at` is a `timestamptz`, which PostgREST renders as ISO-8601 with an offset. */
@Serializable
internal data class EntitlementRowDto(
    val active: Boolean,
    @SerialName("expires_at") val expiresAt: String? = null,
)

/** One pulled row and the `server_seq` PostgREST stamped it with — kept beside the row, not in it, so the change types and the wire format gain no field. */
internal class PulledRow<T>(val serverSeq: Long, val value: T)

/**
 * Thin wrapper over Supabase's PostgREST table endpoints
 * (`/rest/v1/<table>`), generic over the row type so [upsert]/[selectPage]
 * work for every synced table without one near-identical copy each. Every
 * table's Postgres row carries `user_id`, populated by a `DEFAULT auth.uid()`
 * column server-side (see docs/SYNC.md's schema) — the client never sends it
 * explicitly, RLS is what actually enforces a user only ever sees/writes
 * their own rows.
 *
 * Last-write-wins on push is enforced by a Postgres trigger, not here (see
 * docs/SYNC.md): this client's [upsert] is a plain
 * `Prefer: resolution=merge-duplicates` upsert, safe to call unconditionally
 * because the trigger silently discards a stale write rather than this
 * client having to read-before-write.
 *
 * **Both directions bypass the shared client's content negotiation** and use
 * a `Json` configured here. The shared client is configured for TMDB, whose
 * responses want `explicitNulls = false` — and that setting is exactly wrong
 * for a push: PostgREST builds its `ON CONFLICT DO UPDATE SET` from the union
 * of keys in the body, so a field left out of *every* object in a batch is not
 * written and a cleared rating stays on the server. That configuration is not
 * ours to change (`:core:network` is shared), so sync owns its wire format.
 */
internal class SupabasePostgrestClient(
    private val client: HttpClient,
    private val baseUrl: String,
    private val anonKey: String,
) {
    /**
     * Posts [rows] as one upsert. Nulls are written out — `"rating":null`
     * clears the column; leaving the key off would not.
     */
    suspend fun <T> upsert(table: String, accessToken: String, rows: List<T>, serializer: KSerializer<T>) {
        if (rows.isEmpty()) return
        val body = pushJson.encodeToString(ListSerializer(serializer), rows)
        client.post("$baseUrl/rest/v1/$table") {
            applyHeaders(accessToken)
            header(HttpHeaders.Prefer, "resolution=merge-duplicates,return=minimal")
            setBody(TextContent(body, ContentType.Application.Json))
        }.ensureSuccess("upsert into $table")
    }

    /**
     * Inserts [row] as a plain `INSERT`, never an upsert: a row that already exists fails with `409` /
     * `23505` instead of being overwritten. For a write that is only right while the table holds no row
     * for this account (ADR 0036, #801).
     */
    suspend fun <T> insert(table: String, accessToken: String, row: T, serializer: KSerializer<T>) {
        val body = pushJson.encodeToString(ListSerializer(serializer), listOf(row))
        client.post("$baseUrl/rest/v1/$table") {
            applyHeaders(accessToken)
            header(HttpHeaders.Prefer, "return=minimal")
            setBody(TextContent(body, ContentType.Application.Json))
        }.ensureSuccess("insert into $table")
    }

    /**
     * Updates this account's row of [table] to [row] only while its `server_seq` is still [serverSeq], the
     * value it had when it was read: a compare-and-set. True when a row was updated, false when another
     * write moved the sequence first and nothing was written (ADR 0036, #801), or when the last-write-wins
     * trigger discarded the write and kept the stored row. `return=representation` is what tells them apart:
     * PostgREST answers all three with a 2xx, the first with the row under a new `server_seq`, the second
     * with `[]`, the third with the stored row under the `server_seq` it already had. Nulls are
     * written out, as in [upsert].
     */
    suspend fun <T> updateIfUnchanged(table: String, accessToken: String, serverSeq: Long, row: T, serializer: KSerializer<T>): Boolean {
        val body = pushJson.encodeToString(serializer, row)
        val response = client.patch("$baseUrl/rest/v1/$table") {
            applyHeaders(accessToken)
            parameter("server_seq", "eq.$serverSeq")
            header(HttpHeaders.Prefer, "return=representation")
            setBody(TextContent(body, ContentType.Application.Json))
        }
        response.ensureSuccess("update of $table")
        val array = pullJson.parseToJsonElement(response.bodyAsText()) as? JsonArray ?: error("update of $table did not return a JSON array")
        val returned = array.firstOrNull() as? JsonObject ?: return false
        val seq = returned["server_seq"]?.jsonPrimitive?.longOrNull ?: error("update of $table returned no server_seq")
        // The update trigger discards a write older than the stored row (its stamp clamped below the stored one when
        // the server clock reads earlier) by keeping the old row, which still matches the filter and still comes
        // back, with the sequence it had. Only an applied write draws a new one.
        return seq > serverSeq
    }

    /**
     * One page of [table], ordered by the server-assigned `server_seq`, of the
     * rows after [afterSeq]. May return fewer than [limit] rows even when more
     * exist — a server-side `max_rows` cuts the response silently — so an
     * empty page is the only sign a table is drained.
     *
     * `server_seq` is read from the raw JSON rather than decoded into [T]: it
     * is a transport detail of this backend, and the change types are what the
     * rest of the app and its tests build by hand.
     */
    suspend fun <T> selectPage(table: String, accessToken: String, afterSeq: Long, limit: Int, serializer: KSerializer<T>): List<PulledRow<T>> {
        val response = client.get("$baseUrl/rest/v1/$table") {
            applyHeaders(accessToken)
            parameter("select", "*")
            parameter("order", "server_seq.asc")
            parameter("limit", limit)
            parameter("server_seq", "gt.$afterSeq")
        }
        // Before parsing, not after: PostgREST answers an error with a JSON
        // *object*, so reading it as an array would fail with a message that
        // names neither the status nor the cause.
        response.ensureSuccess("select from $table")
        val array = pullJson.parseToJsonElement(response.bodyAsText()) as? JsonArray ?: error("select from $table did not return a JSON array")
        return array.map { element -> pulledRow(table, element, serializer) }
    }

    /**
     * The caller's own `public.entitlement` row (ADR 0019), or null when there
     * is none. No filter is sent: the table's only policy lets a user read
     * their own row, so RLS is the filter, exactly as it is for the synced
     * tables. Unlike those, this read is **not** gated on the `sync_until`
     * claim — it is how a client without one learns that it has paid.
     */
    suspend fun selectEntitlement(accessToken: String): EntitlementRowDto? {
        val response = client.get("$baseUrl/rest/v1/$TABLE_ENTITLEMENT") {
            applyHeaders(accessToken)
            parameter("select", "active,expires_at")
        }
        response.ensureSuccess("select from $TABLE_ENTITLEMENT")
        return pullJson.decodeFromString(ListSerializer(EntitlementRowDto.serializer()), response.bodyAsText()).firstOrNull()
    }

    private fun <T> pulledRow(table: String, element: JsonElement, serializer: KSerializer<T>): PulledRow<T> {
        val row = element as? JsonObject ?: error("select from $table returned a non-object row")
        val seq = row["server_seq"]?.jsonPrimitive?.longOrNull
            ?: error("$table has no server_seq column: apply the sync_server_seq migration (supabase db push)")
        return PulledRow(seq, pullJson.decodeFromJsonElement(serializer, row))
    }

    private fun HttpRequestBuilder.applyHeaders(accessToken: String) {
        header("apikey", anonKey)
        header(HttpHeaders.Authorization, "Bearer $accessToken")
    }

    private companion object {
        const val TABLE_ENTITLEMENT = "entitlement"

        /** `explicitNulls` is the point: see the class KDoc. */
        val pushJson = Json {
            explicitNulls = true
            encodeDefaults = true
        }

        /** PostgREST also returns `user_id` and `server_seq`, which no change type declares. */
        val pullJson = Json {
            ignoreUnknownKeys = true
            isLenient = true
            explicitNulls = false
        }
    }
}
