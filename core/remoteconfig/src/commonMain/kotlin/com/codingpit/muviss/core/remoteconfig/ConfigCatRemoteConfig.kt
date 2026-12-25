package com.codingpit.muviss.core.remoteconfig

import com.codingpit.muviss.core.common.AppClock
import com.codingpit.muviss.core.common.erase.DataEraseFence
import com.codingpit.muviss.core.common.remoteconfig.FeatureRequestProvider
import com.codingpit.muviss.core.common.remoteconfig.RemoteConfig
import com.codingpit.muviss.core.common.remoteconfig.RemoteValues
import com.configcat.ConfigCache
import com.configcat.ConfigCatClient
import com.configcat.DataGovernance
import com.configcat.getValue
import com.configcat.log.LogLevel
import com.configcat.manualPoll
import io.ktor.client.engine.HttpClientEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.concurrent.Volatile

/**
 * [RemoteConfig] served by ConfigCat (ADR 0026).
 *
 * **Manual poll.** The SDK never fetches on its own: [refreshIfStale] does, at
 * startup and on foreground, at most once per [STALE_AFTER_MS]. That keeps a
 * fetch off every screen and makes a background process (a WorkManager job, an
 * iOS BGTask) fetch nothing — those read whatever was stored at the last
 * foreground.
 *
 * **No user.** No user object is ever passed, so evaluation is local and
 * ConfigCat learns only that a device downloaded the config (and its IP, which
 * `docs/PRIVACY.md` says). EU data governance is on for the same reason.
 *
 * Every value falls back to [defaults]: an unreachable CDN, an empty cache and a
 * key that was deleted remotely all read as "the compiled default".
 */
internal class ConfigCatRemoteConfig(
    sdkKey: String,
    engine: HttpClientEngine,
    cache: ConfigCache,
    private val defaults: RemoteValues,
    private val clock: AppClock,
    private val erasures: DataEraseFence,
) : RemoteConfig {

    // Declared before the client: the SDK is handed this wrapper, not `cache`, so its write is fenced (#1061).
    private val fencedCache = FencedConfigCache(cache, erasures)

    private val client: ConfigCatClient = ConfigCatClient(sdkKey) {
        pollingMode = manualPoll()
        configCache = fencedCache
        httpEngine = engine
        dataGovernance = DataGovernance.EU_ONLY
        // The SDK logs the evaluated value at INFO; a served credential must not reach a log.
        logLevel = LogLevel.ERROR
    }

    private val state = MutableStateFlow(defaults)
    override val values: StateFlow<RemoteValues> = state

    private val refreshing = Mutex()
    private var lastFetchEpochMs: Long? = null

    override suspend fun awaitStored(): RemoteValues {
        // Ready means the persisted copy has been read (or there is none) — never a download.
        runCatchingNonCancellation { client.waitForReady() }
        return evaluate()
    }

    override suspend fun refreshIfStale() {
        refreshing.withLock {
            val last = lastFetchEpochMs
            val now = clock.nowEpochMs()
            if (last != null && now - last in 0 until STALE_AFTER_MS) return
            // Taken before the SDK asks TMDB's CDN, and it is what the SDK's write below is checked against.
            val requestedAt = erasures.request()
            fencedCache.requestedAt = requestedAt
            // Not cancellable: the SDK's fetch runs in its own coroutine and writes the cache there, so a
            // cancelled caller would leave that write to land later, checked against a count armed by a
            // refresh that started after an erase (#1080). Waiting for forceRefresh means the write has
            // finished, or been abandoned, before this returns; the SDK's own request timeouts bound it.
            withContext(NonCancellable) { runCatchingNonCancellation { client.forceRefresh() } }
            // A failed fetch still counts: retrying on every foreground would hammer the CDN offline. But a refresh an erase
            // overlapped had its write fenced (the count moved), so it did not complete: the next foreground refresh fetches
            // again instead of reading defaults for the rest of the hour (#1091).
            lastFetchEpochMs = if (erasures.request() == requestedAt) now else null
            evaluate()
        }
    }

    private fun evaluate(): RemoteValues {
        val next = runCatchingNonCancellation {
            // One snapshot for every key: a refresh landing between two reads would otherwise publish a
            // mix of two served configs, such as sync from one and co-watch from the next.
            val config = client.snapshot()
            RemoteValues(
                byokEnabled = config.getValue(KEY_BYOK_ENABLED, defaults.byokEnabled),
                tmdbFallbackReadToken = tmdbReadTokenOrNull(config.getValue(KEY_TMDB_FALLBACK_TOKEN, "")),
                featureRequestProvider = FeatureRequestProvider.fromStored(
                    config.getValue(KEY_FEATURE_REQUEST_PROVIDER, defaults.featureRequestProvider.key),
                ),
                featureRequestUrl = config.getValue(KEY_FEATURE_REQUEST_URL, defaults.featureRequestUrl.orEmpty())
                    .trim()
                    .takeIf { it.isNotEmpty() },
                bugReportUrl = config.getValue(KEY_BUG_REPORT_URL, defaults.bugReportUrl.orEmpty())
                    .trim()
                    .takeIf { it.isNotEmpty() },
                nextPickDefaultResultMode = config.getValue(KEY_NEXT_PICK_DEFAULT_RESULT_MODE, defaults.nextPickDefaultResultMode)
                    .trim()
                    .ifEmpty { defaults.nextPickDefaultResultMode },
                lineupUrl = servedLineupUrl(config.getValue(KEY_LINEUP_URL, ""), defaults.lineupUrl),
                syncEnabled = config.getValue(KEY_SYNC_ENABLED, defaults.syncEnabled),
                coWatchEnabled = config.getValue(KEY_COWATCH_ENABLED, defaults.coWatchEnabled),
                paywallEnabled = config.getValue(KEY_PAYWALL_ENABLED, defaults.paywallEnabled),
            )
        } ?: defaults
        state.value = next
        return next
    }

    private inline fun <T> runCatchingNonCancellation(block: () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    /**
     * The cache the SDK writes its fetched config through. The SDK does that write itself, inside the awaited
     * `forceRefresh` (its `fetchConfig` calls `writeCache` before the answer is returned), so nothing on our side
     * is around it to take the fence: this wrapper does. [requestedAt] is set by [refreshIfStale] under its lock,
     * before `forceRefresh`, and starts at the count at construction, so a write can never be unfenced. Because
     * [refreshIfStale] does not return until `forceRefresh` has, no write outlives the [requestedAt] it was
     * checked against (#1080).
     */
    private class FencedConfigCache(
        private val delegate: ConfigCache,
        private val erasures: DataEraseFence,
    ) : ConfigCache {
        @Volatile
        var requestedAt: Long = erasures.request()

        override suspend fun read(key: String): String? = delegate.read(key)

        override suspend fun write(key: String, value: String) {
            erasures.write(requestedAt) { delegate.write(key, value) }
        }
    }

    companion object {
        /**
         * The served value only replaces the built-in credential when it has the shape of a
         * TMDB v4 read token (a JWT: `eyJ…` and three dot-separated base64url parts). ConfigCat
         * cannot store an empty text setting, so "use the built-in one" is any placeholder —
         * `none`, `-`, or the `""` its editor saves when you type two quotes — and a placeholder
         * sent as a Bearer token would fail every TMDB request as Unauthorized.
         */
        internal fun tmdbReadTokenOrNull(served: String): String? = served.trim().takeIf { TMDB_READ_TOKEN.matches(it) }

        /**
         * `off` turns the served Lineup off; an https URL replaces the compiled one. Anything else
         * (missing key, placeholder, plain http) keeps [default].
         */
        internal fun servedLineupUrl(served: String, default: String?): String? {
            val value = served.trim()
            return when {
                value.equals("off", ignoreCase = true) -> null
                value.startsWith("https://") -> value
                else -> default
            }
        }

        private val TMDB_READ_TOKEN = Regex("""eyJ[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+""")

        const val KEY_BYOK_ENABLED = "byokEnabled"
        const val KEY_TMDB_FALLBACK_TOKEN = "tmdbFallbackReadToken"
        const val KEY_FEATURE_REQUEST_PROVIDER = "featureRequestProvider"
        const val KEY_FEATURE_REQUEST_URL = "featureRequestUrl"
        const val KEY_BUG_REPORT_URL = "bugReportUrl"
        const val KEY_NEXT_PICK_DEFAULT_RESULT_MODE = "nextPickDefaultResultMode"
        const val KEY_LINEUP_URL = "lineupUrl"
        const val KEY_SYNC_ENABLED = "syncEnabled"
        const val KEY_PAYWALL_ENABLED = "paywallEnabled"
        const val KEY_COWATCH_ENABLED = "coWatchEnabled"

        /** One fetch per hour per active device is the budget ADR 0026 sets against the free tier. */
        const val STALE_AFTER_MS: Long = 60L * 60L * 1000L
    }
}
