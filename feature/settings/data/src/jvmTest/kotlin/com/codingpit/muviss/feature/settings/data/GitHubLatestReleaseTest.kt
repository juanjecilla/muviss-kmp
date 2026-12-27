package com.codingpit.muviss.feature.settings.data

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondError
import io.ktor.client.plugins.UserAgent
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class GitHubLatestReleaseTest {

    private val stable = """{"tag_name":"v1.7.0","draft":false,"prerelease":false,"name":"Muviss 1.7.0","html_url":"x"}"""

    private fun clientAnswering(handler: MockRequestHandleScope.(HttpRequestData) -> HttpResponseData): HttpClient = HttpClient(MockEngine { request -> handler(request) })

    @Test
    fun a_stable_latest_release_returns_its_tag() = runTest {
        val client = clientAnswering { request -> respond(stable, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json")) }
        assertEquals("v1.7.0", GitHubLatestRelease(client).latestStableVersion())
    }

    @Test
    fun a_draft_or_pre_release_answer_is_no_answer() {
        assertNull(GitHubLatestRelease.parseLatestTag("""{"tag_name":"v1.8.0-rc1","prerelease":true}"""))
        assertNull(GitHubLatestRelease.parseLatestTag("""{"tag_name":"v1.8.0","draft":true}"""))
        assertNull(GitHubLatestRelease.parseLatestTag("not json"))
        assertNull(GitHubLatestRelease.parseLatestTag("""{"message":"Not Found"}"""))
    }

    @Test
    fun rate_limited_offline_and_server_errors_are_silent_null() = runTest {
        for (status in listOf(HttpStatusCode.Forbidden, HttpStatusCode.TooManyRequests, HttpStatusCode.InternalServerError)) {
            val client = clientAnswering { respond("""{"message":"API rate limit exceeded"}""", status) }
            assertNull(GitHubLatestRelease(client).latestStableVersion(), "status $status")
        }
        val offline = clientAnswering { respondError(HttpStatusCode.ServiceUnavailable) }
        assertNull(GitHubLatestRelease(offline).latestStableVersion())
    }

    @Test
    fun a_transport_failure_while_offline_is_silent_null() = runTest {
        val unreachable = clientAnswering { throw java.net.UnknownHostException("api.github.com") }
        assertNull(GitHubLatestRelease(unreachable).latestStableVersion())
    }

    @Test
    fun the_request_goes_to_the_latest_release_endpoint_with_only_the_generic_user_agent() = runTest {
        var seen: HttpRequestData? = null
        val client = HttpClient(
            MockEngine { request ->
                seen = request
                respond(stable, HttpStatusCode.OK)
            },
        ) {
            install(UserAgent) { agent = "Muviss" }
        }
        GitHubLatestRelease(client).latestStableVersion()
        val request = seen!!
        assertEquals("https://api.github.com/repos/juanjecilla/muviss-kmp/releases/latest", request.url.toString())
        assertEquals("Muviss", request.headers[HttpHeaders.UserAgent])
        assertTrue(request.url.parameters.isEmpty(), "no query parameters may identify the install")
    }
}
