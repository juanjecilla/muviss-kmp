package com.codingpit.muviss.appfunctions

import com.codingpit.muviss.core.common.AppClock
import com.codingpit.muviss.core.network.MetadataProvider
import com.codingpit.muviss.core.network.MetadataProviderRegistry
import com.codingpit.muviss.feature.collection.api.CollectionApi
import com.codingpit.muviss.feature.progress.api.ProgressApi
import com.codingpit.muviss.models.MediaDetails
import com.codingpit.muviss.models.MediaId
import com.codingpit.muviss.models.MediaSummary
import com.codingpit.muviss.models.SourceId
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.lang.reflect.Proxy
import kotlin.test.Test
import kotlin.test.assertEquals

/** #1762: an app function can be what starts the process, so adding a title waits for the stored language. */
class AppFunctionAddToLibraryTest {

    private var language = "en-US"
    private val storedLanguage = CompletableDeferred<String>()
    private val added = mutableListOf<String>()

    private val provider = object : MetadataProvider by unused(MetadataProvider::class.java) {
        override val source = SourceId.TMDB

        // The title is what TMDB would answer in the language it is asked for.
        override suspend fun details(id: MediaId) = MediaDetails(MediaSummary(id, "title in $language"))
    }

    private val collection = object : CollectionApi by unused(CollectionApi::class.java) {
        override suspend fun add(details: MediaDetails) {
            added += details.summary.title
        }
    }

    @Test
    fun adding_a_title_waits_for_the_stored_language() = runBlocking {
        val library = AppFunctionLibrary(
            progress = unused(ProgressApi::class.java),
            collection = collection,
            providers = MetadataProviderRegistry(listOf(provider)),
            clock = object : AppClock {
                override fun nowEpochMs(): Long = 0L
            },
            awaitLocale = { language = storedLanguage.await() },
        )

        val adding = launch { library.addToLibrary(MediaId.tmdbMovie("603")) }
        storedLanguage.complete("es-ES")
        adding.join()

        assertEquals(listOf("title in es-ES"), added)
    }
}

private fun <T : Any> unused(type: Class<T>): T = checkNotNull(
    type.cast(
        Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, method, _ ->
            throw UnsupportedOperationException("${type.simpleName}.${method.name} is not used by this test")
        },
    ),
)
