package com.codingpit.muviss.core.common.crash

/** The breadcrumb category every navigation crumb is filed under; Sentry shows it beside the message. */
internal const val NAVIGATION_CATEGORY = "navigation"

/** What a navigation crumb says when the route is missing or not a plain class name. Never the raw route. */
internal const val UNKNOWN_SCREEN = "unknown"

private const val MAX_SCREEN_NAME_LENGTH = 64
private val SCREEN_NAME = Regex("[A-Za-z_][A-Za-z0-9_$]*")

/**
 * The screen a navigation crumb names: the simple class name of a type-safe route
 * (`PickSessionRoute`), never its arguments, query or any id or title it may carry.
 *
 * Navigation Compose hands over the destination's *pattern* (`pkg.DetailRoute/{mediaId}`),
 * so the arguments are not in it to begin with; this still cuts at `?` and `/` and then
 * accepts only a plain identifier, so a value that ever ended up in the route string
 * cannot reach Sentry through here.
 */
internal fun screenNameOf(route: String?): String {
    if (route == null) return UNKNOWN_SCREEN
    val simple = route.substringBefore('?').substringBefore('/').substringAfterLast('.')
    return if (simple.length <= MAX_SCREEN_NAME_LENGTH && SCREEN_NAME.matches(simple)) simple else UNKNOWN_SCREEN
}
