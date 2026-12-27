package com.codingpit.muviss.feature.settings.domain

import kotlinx.coroutines.flow.Flow

/** Where the desktop update notice links and asks (#82, ADR 0041). The release page is built from the version, never read from GitHub. */
object UpdateNoticeLinks {
    const val RELEASES_PAGE = "https://github.com/juanjecilla/muviss-kmp/releases"
    const val LATEST_RELEASE_API = "https://api.github.com/repos/juanjecilla/muviss-kmp/releases/latest"

    /** The download page for one release. [tag] must already be a validated [UpdateVersions.validTag], spelled as GitHub spelled it. */
    fun releasePage(tag: String): String = "$RELEASES_PAGE/tag/$tag"
}

/** What the update check stores on this device (`appSettings`, per device, never synced or exported). */
data class UpdateNoticeState(
    val enabled: Boolean = false,
    val checkedAtEpochMs: Long? = null,
    /** The newest stable release tag GitHub answered with, validated by [UpdateVersions]; null until a check succeeds. */
    val latestVersion: String? = null,
)

/** The notice as Settings shows it: a version only when it is newer than the build running now. */
data class UpdateNotice(val enabled: Boolean = false, val availableVersion: String? = null)

/**
 * Version strings as this app reads them. A stable version is dot-separated numbers with an optional leading `v`
 * (`v1.6.0`, `1.10`). Anything else is not a version we compare: a pre-release (`1.8.0-rc1`), a developer build's
 * label, or a malformed tag. Parsing refuses those, so a pre-release can never raise the notice, and a label can
 * never look newer than a release.
 */
object UpdateVersions {
    private val STABLE = Regex("""v?\d+(\.\d+)*""")

    /** The numeric parts of a stable version, or null when [raw] is not one. Used for comparison only. */
    fun parse(raw: String?): List<Int>? {
        if (raw == null || !STABLE.matches(raw)) return null
        return raw.removePrefix("v").split('.').map { it.toIntOrNull() ?: return null }
    }

    /**
     * The tag as GitHub spelled it, when it is a stable version (`v1.6.0` stays `v1.6.0`, `1.01.0` stays `1.01.0`), so the
     * link opens the release that was answered. Only [isNewer] compares numbers.
     */
    fun validTag(raw: String?): String? = if (parse(raw) == null) null else raw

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

/**
 * When a switch tap was made, taken at the tap before it waits for an earlier tap to be written. [erasures] fences an
 * erase in this process; [atEpochMs] is compared with the erase stamp in the database, which another process on the
 * same profile also writes.
 */
data class UpdateSwitchRequest(val erasures: Long, val atEpochMs: Long)

/**
 * The on-device record of the check. Writes are per device and must not touch the synced library. The database is the
 * arbiter: two desktop processes on one profile share nothing else, so every fence below is a conditional write.
 */
interface UpdateNoticeStore {
    fun observe(): Flow<UpdateNoticeState>

    /** Read at the tap, before the tap waits for its turn; the write compares against it. */
    fun switchRequest(): UpdateSwitchRequest

    /** Writes the switch; refused, and nothing is recreated, when Delete all data ran at or after [request]. Off revokes the claim in flight. */
    suspend fun setEnabled(enabled: Boolean, request: UpdateSwitchRequest)

    /**
     * Claims today's check in one atomic write, and returns the claim's token, or null when nothing was claimed. A
     * claim needs the switch on and one of these: no check yet (missing), a stamp at or before [dueBefore], or a stamp
     * greater than [futureAfter] (a clock set back). A claim stamps [now] before the request, so a failure is not
     * retried until the next day, and two overlapping checks cannot both claim.
     */
    suspend fun claimAttempt(now: Long, dueBefore: Long, futureAfter: Long): Long?

    /** True while [claim] is still the stored claim and the switch is on: no Off, erase or newer claim since, in any process. */
    suspend fun isClaimCurrent(claim: Long): Boolean

    /** Stores [version] only while [claim] is still current (see [isClaimCurrent]). Returns false, and writes nothing, otherwise. */
    suspend fun recordLatestVersion(claim: Long, version: String): Boolean

    /**
     * Gives back [claim]'s daily stamp when its answer could not be stored, so the next Settings visit checks again
     * instead of waiting a day for a version that was already received. Does nothing if [claim] is no longer current.
     */
    suspend fun releaseClaim(claim: Long)
}
