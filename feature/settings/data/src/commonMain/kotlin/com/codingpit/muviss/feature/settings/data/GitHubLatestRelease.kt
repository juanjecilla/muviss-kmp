package com.codingpit.muviss.feature.settings.data

import com.codingpit.muviss.feature.settings.domain.LatestReleaseSource
import com.codingpit.muviss.feature.settings.domain.UpdateNoticeLinks
import io.ktor.client.HttpClient
import io.ktor.client.request.accept
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * Asks GitHub's Releases API for the latest release's tag (#82, ADR 0041). It runs on a client derived from the
 * shared one (bound in `SettingsDataModule`), which already sends nothing identifying. Nothing is added to the shared
 * client here.
 *
 * `releases/latest` already skips pre-releases and drafts; the flags are read anyway so a change to GitHub's
 * answer cannot put a pre-release in front of someone. Every failure (offline, rate limited, a malformed body)
 * is null, which the caller treats as "no answer": the notice stays as it was and nothing is shown.
 */
class GitHubLatestRelease(private val client: HttpClient) : LatestReleaseSource {

    override suspend fun latestStableVersion(): String? = try {
        val response = client.get(UpdateNoticeLinks.LATEST_RELEASE_API) { accept(ContentType.Application.Json) }
        if (response.status.isSuccess()) parseLatestTag(response.bodyAsText()) else null
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    internal companion object {
        private val json = Json { ignoreUnknownKeys = true }

        /** The tag of a stable release, or null for a draft, a pre-release, or a body that is not a release. */
        fun parseLatestTag(body: String): String? {
            val release = runCatching { json.decodeFromString<LatestRelease>(body) }.getOrNull() ?: return null
            return release.tagName.takeIf { !release.draft && !release.prerelease }
        }
    }
}

@Serializable
private data class LatestRelease(
    @SerialName("tag_name") val tagName: String,
    val draft: Boolean = false,
    val prerelease: Boolean = false,
)
