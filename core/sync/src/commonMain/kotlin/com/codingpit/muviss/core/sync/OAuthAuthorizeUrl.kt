package com.codingpit.muviss.core.sync

/**
 * Whether [url] is the page that starts an OAuth sign-in on this build's own backend.
 *
 * iOS opens that one page in an in-app authentication sheet and every other link in the
 * browser (#33), and both arrive through the same Compose `UriHandler`. The whole address up
 * to the query is compared, so a link that merely mentions the path never matches. Always
 * false on a build with no backend configured.
 */
fun isOAuthAuthorizeUrl(url: String): Boolean = isOAuthAuthorizeUrl(url, baseUrl = MuvissBuildConfig.SUPABASE_URL)

internal fun isOAuthAuthorizeUrl(url: String, baseUrl: String): Boolean = baseUrl.isNotBlank() && url.startsWith("$baseUrl/auth/v1/authorize?")
