/**
 * What `:app:webApp` sends to Sentry so a minified web stack trace reads as Kotlin again (#161).
 *
 * The Android build does the same for the R8 mapping through the Sentry Gradle plugin. Web has no plugin, so the build
 * runs `sentry-cli sourcemaps upload` over the production bundle, and these are the pure parts of that: whether it is
 * configured, the release it stamps, and the command line. They live here so a test can pin them.
 *
 * The release must be exactly what the browser SDK sends. `MuvissCrashReporting.releaseOf` builds it as
 * `<namespace>@<versionName>+<versionCode>` and web's namespace is the application id (ADR 0033), so the two are the
 * same string only while this file and that one agree.
 */
object WebSourceMaps {
    /** The application id; web reports it as its release namespace, as Android and desktop do. */
    const val RELEASE_NAMESPACE = "com.codingpit.muviss"

    fun releaseOf(versionName: String, versionCode: Int): String = "$RELEASE_NAMESPACE@$versionName+$versionCode"

    /** Off unless all three are present, the posture of the Android upload: a fresh clone and CI's per-PR builds have none. */
    fun isConfigured(authToken: String?, org: String?, project: String?): Boolean = listOf(authToken, org, project).all { !it.isNullOrBlank() }

    fun hasMaps(fileNames: List<String>): Boolean = fileNames.any { it.endsWith(".map") }

    /**
     * The token is not an argument: `sentry-cli` reads `SENTRY_AUTH_TOKEN` from the environment, and a process list is
     * readable by anyone on the machine. The site is served from its root, hence `~/`.
     */
    fun uploadArguments(org: String, project: String, release: String, dist: Int, directory: String): List<String> = listOf(
        "sentry-cli", "sourcemaps", "upload",
        "--org", org,
        "--project", project,
        "--release", release,
        "--dist", dist.toString(),
        "--url-prefix", "~/",
        directory,
    )
}
