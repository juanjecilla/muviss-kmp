package com.codingpit.muviss.core.sync.supabase

import com.codingpit.muviss.core.sync.OAUTH_REDIRECT_URI
import com.codingpit.muviss.core.sync.OAuthProvider
import com.codingpit.muviss.core.sync.isOAuthAuthorizeUrl
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class OAuthAuthorizeUrlTest {
    private val base = "https://project.example.co"

    @Test
    fun `the url the auth client builds is recognised for every provider`() {
        val client = SupabaseAuthClient(HttpClient(MockEngine { respond("") }), baseUrl = base, anonKey = "anon")

        OAuthProvider.entries.forEach {
            assertTrue(isOAuthAuthorizeUrl(client.authorizeUrl(it, OAUTH_REDIRECT_URI, "challenge"), base))
        }
    }

    @Test
    fun `other links are not recognised`() {
        listOf(
            "https://www.imdb.com/title/tt0111161/",
            "$base/auth/v1/logout?x=1",
            "$base.evil.test/auth/v1/authorize?provider=github",
            "https://evil.test/auth/v1/authorize?provider=github",
            "https://evil.test/?next=$base/auth/v1/authorize?provider=github",
        ).forEach { assertFalse(isOAuthAuthorizeUrl(it, base), it) }
    }

    @Test
    fun `a build with no backend recognises nothing`() {
        assertFalse(isOAuthAuthorizeUrl("/auth/v1/authorize?provider=github", baseUrl = ""))
    }
}
