package com.codingpit.muviss.core.network.tmdb

import com.codingpit.muviss.core.network.DefaultMetadataLocale
import com.codingpit.muviss.core.network.createHttpClient
import com.codingpit.muviss.models.MetadataError
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

/**
 * #92: the failure paths through the platform's real engine (OkHttp, Darwin, Js), not MockEngine. The mock tests
 * prove the mapping; these prove each engine reports a refused connection as something the mapping turns into
 * [MetadataError.Offline]. Port 9 on loopback is closed, so the connection is refused at once and nothing leaves the
 * machine. Refused is not airplane mode: it proves the exception type, not what a phone with no network reports.
 */
class TmdbRealEngineFailureTest {

    @Test
    fun a_refused_connection_on_the_real_engine_is_Offline() = runTest {
        val provider = TmdbProvider(
            client = createHttpClient(),
            credentialSource = FixedTmdbCredentialSource(TmdbCredentials(apiKey = API_KEY)),
            locale = DefaultMetadataLocale(),
            retryPolicy = TmdbRetryPolicy(jitterMs = 0, delay = {}),
            maxConcurrentRequests = TmdbProvider.DEFAULT_MAX_CONCURRENT_REQUESTS,
            baseUrl = "http://127.0.0.1:9/3",
        )

        // Off the test scheduler: its virtual clock would fire any engine timeout at once.
        val error = withContext(Dispatchers.Default) {
            assertFailsWith<MetadataError> { provider.search("matrix") }
        }

        assertIs<MetadataError.Offline>(error)
    }
}
