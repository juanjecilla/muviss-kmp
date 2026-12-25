package com.codingpit.muviss.core.common.crash

/**
 * Whether a breadcrumb is one a Sentry SDK recorded by itself about the network.
 * A report must not carry them (#1668): an HTTP one holds the request URL, and
 * `docs/PRIVACY.md` says no TMDB query content is sent. The connectivity ones
 * hold no URL, but record when the connection changed. `docs/PRIVACY.md` lists the connection
 * type among the Android device details, not a history of changes, so these stay out.
 *
 * One rule for every platform. The names, by SDK:
 *  - type `http` / category `http`: Apple's `NSURLSession` tracking, and the
 *    HTTP client integrations on Android and the JVM (none is installed today);
 *  - category `fetch` / `xhr`: the browser SDK;
 *  - category `network.event` (Android) and `device.connectivity` (Apple): the
 *    connection changed.
 */
internal fun isNetworkBreadcrumb(type: String?, category: String?): Boolean = type == "http" || category in networkCategories

private val networkCategories = setOf("http", "fetch", "xhr", "network.event", "device.connectivity")
