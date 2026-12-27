package com.codingpit.muviss.feature.search.data

import app.cash.sqldelight.async.coroutines.awaitAsOneOrNull
import com.codingpit.muviss.core.common.AppClock
import com.codingpit.muviss.core.common.AppDispatchers
import com.codingpit.muviss.core.common.erase.DataEraseFence
import com.codingpit.muviss.core.common.remoteconfig.RemoteConfig
import com.codingpit.muviss.core.database.LineupCache
import com.codingpit.muviss.core.database.LineupCacheQueries
import com.codingpit.muviss.core.network.MetadataLocale
import com.codingpit.muviss.feature.search.domain.Lineup
import com.codingpit.muviss.feature.search.domain.LineupParser
import com.codingpit.muviss.feature.search.domain.LineupRepository
import com.codingpit.muviss.feature.search.domain.LineupResult
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * The Lineup at Remote Config's `lineupUrl` (ADR 0040), kept in `lineupCache`, with the copy built into the app
 * underneath. No URL (`off`) means the built-in copy alone, whatever is stored.
 *
 * [client] is the app's plain shared client: the request carries nothing about the person, and never TMDB's credential.
 */
@Suppress("LongParameterList") // one Koin binding per dependency
class HttpLineupRepository(
    private val client: HttpClient,
    private val queries: LineupCacheQueries,
    private val remoteConfig: RemoteConfig,
    private val locale: MetadataLocale,
    private val clock: AppClock,
    private val dispatchers: AppDispatchers,
    private val erasures: DataEraseFence,
) : LineupRepository {

    private val refreshing = Mutex()

    override fun region(): String = locale.region

    override suspend fun lineup(): Lineup = withContext(dispatchers.io) {
        val url = remoteConfig.awaitStored().lineupUrl ?: return@withContext bundled
        val text = row(url)?.json ?: return@withContext bundled
        val sets = LineupParser.setRefs(text).associateWith { row(besideLineup(url, it))?.json }
        (LineupParser.parse(text) { sets[it] } as? LineupResult.Readable)?.lineup ?: bundled
    }

    /**
     * Asks for the file at most once per [CHECK_EVERY_MS], unless [force] (the person's own Refresh). A call made while
     * another is fetching waits for it, then checks again: a check the other one just made is not repeated, so the
     * caller reads the copy that fetch saved. Only an answer counts as a check, so an app that was offline asks again the
     * next time. Never throws for a failure: the copy in hand stays.
     */
    override suspend fun refreshIfStale(force: Boolean) = refreshing.withLock {
        try {
            withContext(dispatchers.io) { refresh(force) }
        } catch (e: CancellationException) {
            throw e
        } catch (@Suppress("TooGenericExceptionCaught", "SwallowedException") e: Exception) {
            // Offline, a slow server, a full disk: the copy in hand stays, and the next foreground asks again.
        }
    }

    private suspend fun refresh(force: Boolean) {
        val requestedAt = erasures.request()
        val url = remoteConfig.awaitStored().lineupUrl ?: return
        val now = clock.nowEpochMs()
        val held = row(url)
        // A stamp from the future (the clock was set back) is not a recent check.
        if (!force && held != null && now - held.checkedAtEpochMs in 0 until CHECK_EVERY_MS) return
        val lineup = fetch(url, held, now) { LineupParser.parse(it) !is LineupResult.Unreadable || LineupParser.setRefs(it).isNotEmpty() } ?: return
        // A later format is a check like any other, but the copy in hand is worth more than one nobody here can read.
        val newer = lineup.json?.let { LineupParser.parse(it) } is LineupResult.NewerFormat
        val kept = if (newer) LineupCache(url, held?.json, held?.etag, now) else lineup
        val sets = kept.json?.let(LineupParser::setRefs).orEmpty().map { ref ->
            val setUrl = besideLineup(url, ref)
            row(setUrl).let { stored -> fetch(setUrl, stored, now, LineupParser::isSet) ?: stored }
        }
        // A set that has never arrived leaves its shelf out, so the whole check is owed again.
        val checkedAt = if (sets.any { it == null }) NEVER else now
        erasures.write(requestedAt) {
            queries.transaction {
                (sets.filterNotNull() + kept.copy(checkedAtEpochMs = checkedAt)).forEach { queries.upsert(it.url, it.json, it.etag, it.checkedAtEpochMs) }
                queries.deleteOthers(sets.mapNotNull { it?.url } + url)
            }
        }
    }

    /**
     * What the server says [url] holds now, or null when it did not say, or said something [usable] refuses: a sign-in
     * page of a hotel's Wi-Fi answers 200 too. In a browser the page cannot read `ETag` across origins, so none is
     * stored or sent there and the browser's own cache does this work.
     */
    private suspend fun fetch(url: String, held: LineupCache?, now: Long, usable: (String) -> Boolean): LineupCache? {
        val response = client.get(url) { held?.etag?.let { header(HttpHeaders.IfNoneMatch, it) } }
        if (response.status == HttpStatusCode.NotModified) return held?.copy(checkedAtEpochMs = now)
        if (response.status != HttpStatusCode.OK) return null
        val text = response.bodyAsText()
        return if (text.length <= MAX_CHARS && usable(text)) LineupCache(url, text, response.headers[HttpHeaders.ETag], now) else null
    }

    private suspend fun row(url: String): LineupCache? = queries.selectByUrl(url).awaitAsOneOrNull()

    private fun besideLineup(url: String, ref: String) = "${url.substringBeforeLast('/')}/$ref"

    private companion object {
        const val CHECK_EVERY_MS = 6L * 60 * 60 * 1000
        const val NEVER = 0L

        /** Far above any real Lineup or set; anything longer is not one, and is not stored. */
        const val MAX_CHARS = 1_000_000

        /** `BundledLineupTest` holds that the copy built into the app reads. */
        val bundled: Lineup by lazy { (LineupParser.parse(BUNDLED_LINEUP) as LineupResult.Readable).lineup }
    }
}
