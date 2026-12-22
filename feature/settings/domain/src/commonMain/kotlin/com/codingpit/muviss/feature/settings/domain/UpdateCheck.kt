package com.codingpit.muviss.feature.settings.domain

import kotlinx.coroutines.flow.Flow

/** Where the desktop update notice links and asks (#82, ADR 0041). The release page is built from the version, never read from GitHub. */
object UpdateNoticeLinks {
    const val RELEASES_PAGE = "https://github.com/juanjecilla/muviss-kmp/releases"
    const val LATEST_RELEASE_API = "https://api.github.com/repos/juanjecilla/muviss-kmp/releases/latest"

    /** The download page for one stable version. [version] must already be a validated [UpdateVersions] string. */
    fun releasePage(version: String): String = "$RELEASES_PAGE/tag/v$version"
}

/** What the update check stores on this device (`appSettings`, per device, never synced or exported). */
data class UpdateNoticeState(
    val enabled: Boolean = false,
    val checkedAtEpochMs: Long? = null,
    /** The newest stable version GitHub answered with, validated by [UpdateVersions]; null until a check succeeds. */
    val latestVersion: String? = null,
    /** The version whose banner the person dismissed; null when none was. */
    val dismissedVersion: String? = null,
)

/**
 * The notice as the app shows it: [availableVersion] only when it is newer than the build running now, for Settings, and
 * [bannerVersion] only while it is also newer than the one whose banner was dismissed (#1464). Dismissing the banner
 * leaves the Settings row as it is.
 */
data class UpdateNotice(val enabled: Boolean = false, val availableVersion: String? = null, val bannerVersion: String? = null)

/**
 * Version strings as this app reads them. A stable version is dot-separated numbers with an optional leading `v`
 * (`v1.6.0`, `1.10`). Anything else is not a version we compare: a pre-release (`1.8.0-rc1`), a developer build's
 * label, or a malformed tag. Parsing refuses those, so a pre-release can never raise the notice, and a label can
 * never look newer than a release.
 */
object UpdateVersions {
    private val STABLE = Regex("""v?\d+(\.\d+)*""")

    /** The numeric parts of a stable version, or null when [raw] is not one. */
    fun parse(raw: String?): List<Int>? {
        if (raw == null || !STABLE.matches(raw)) return null
        return raw.removePrefix("v").split('.').map { it.toIntOrNull() ?: return null }
    }

    /** The version without its leading `v`, when it is stable; the form [UpdateNoticeLinks.releasePage] takes. */
    fun normalise(raw: String?): String? = parse(raw)?.joinToString(".")

    /** True only when both sides parse and [latest] is strictly greater; missing parts count as zero (`1.6` equals `1.6.0`). */
    fun isNewer(latest: String?, current: String?): Boolean {
        val a = parse(latest) ?: return false
        val b = parse(current) ?: return false
        for (i in 0 until maxOf(a.size, b.size)) {
            val x = a.getOrElse(i) { 0 }
            val y = b.getOrElse(i) { 0 }
            if (x != y) return x > y
        }
        return false
    }
}

/** The one network question the notice asks: the newest stable release's version, or null for any failure. */
interface LatestReleaseSource {
    /** Never throws: an offline, rate-limited, malformed or pre-release answer is null and the caller stays silent. */
    suspend fun latestStableVersion(): String?
}

/** The on-device record of the check. Writes are per device and must not touch the synced library. */
interface UpdateNoticeStore {
    fun observe(): Flow<UpdateNoticeState>
    suspend fun setEnabled(enabled: Boolean)

    /** Stamps that a check was attempted now, before the request, so a failure is not retried until the next day. */
    suspend fun recordAttempt(checkedAtEpochMs: Long)
    suspend fun recordLatestVersion(version: String)

    /** Keeps the banner for [version], and for any older one, from showing again on this device. */
    suspend fun dismissBanner(version: String)
}
