package com.codingpit.muviss.feature.search.ui

import androidx.compose.ui.geometry.Size

/** The picture a gallery page draws. [Nothing] is an empty page: no picture has loaded to draw yet, or none can. */
internal enum class ShownImage { Original, Replacement, Tapped, Nothing }

/**
 * The user zoom past which a page asks for the source's original file (#998). Telephoto's zoom runs 1x to 4x; at 2x the
 * w780 or w1280 copy is already being enlarged to a sharp-looking degree on a phone, so the larger file is worth its
 * bytes only beyond it.
 */
internal const val ORIGINAL_ZOOM_THRESHOLD = 2f

/**
 * True once a page should load its original file: the person has zoomed past [ORIGINAL_ZOOM_THRESHOLD], or has already
 * done so on this page ([latched]). Latched, so zooming back out does not drop the larger copy and reload it.
 */
internal fun wantsOriginal(userZoom: Float, latched: Boolean): Boolean = latched || userZoom >= ORIGINAL_ZOOM_THRESHOLD

/**
 * The source's original file for a sized TMDB gallery URL (`.../t/p/w1280/abc.jpg` becomes `.../t/p/original/abc.jpg`),
 * or null when the URL has no size segment to swap, as with stills, which are already served at `original`.
 */
internal fun originalUrlOf(url: String): String? = url.takeIf { SIZE_SEGMENT.containsMatchIn(it) }?.replace(SIZE_SEGMENT, "/t/p/original/")

private val SIZE_SEGMENT = Regex("/t/p/w\\d+/")

/**
 * What a gallery page draws, as a function of how its loads stand.
 *
 * The original file, once it has loaded, replaces whatever else is on screen (#998); until then the page keeps the
 * picture it had as its placeholder. A page that replaces the tapped image draws the replacement once the replacement
 * has loaded. Until then it draws the tapped image once that has loaded, which is what keeps the picture on screen while
 * the larger copy loads, and what stays if that copy fails. Before the tapped image has loaded it draws nothing. A page that does not replace the tapped
 * image has nothing to fall back to, so it draws its own picture or nothing. A failed load never changes the answer on
 * its own; it only means the other load is what stays.
 */
internal fun shownImage(
    replacesSeed: Boolean,
    replacementLoaded: Boolean,
    tappedLoaded: Boolean,
    originalLoaded: Boolean = false,
): ShownImage = when {
    originalLoaded -> ShownImage.Original
    replacementLoaded -> ShownImage.Replacement
    replacesSeed && tappedLoaded -> ShownImage.Tapped
    else -> ShownImage.Nothing
}

/**
 * True when a page has nothing to draw and nothing is coming: it draws no picture, and every load it depends on has
 * failed. A replacing page depends on the tapped image too, because that is what it falls back to; a page that replaces
 * nothing depends on its own picture alone. Anything else with nothing drawn is still loading.
 */
internal fun pageFailed(shown: ShownImage, replacesSeed: Boolean, replacementFailed: Boolean, tappedFailed: Boolean): Boolean = shown == ShownImage.Nothing && replacementFailed && (!replacesSeed || tappedFailed)

/**
 * The size of the picture the page draws, which Telephoto's bounds are computed from. Null when nothing is drawn, or the
 * drawn picture has not been measured yet. [replacementSize] and [tappedSize] are the sizes of each load, known once that
 * load has succeeded.
 */
internal fun shownSize(shown: ShownImage, replacementSize: Size?, tappedSize: Size?, originalSize: Size? = null): Size? = when (shown) {
    ShownImage.Original -> originalSize
    ShownImage.Replacement -> replacementSize
    ShownImage.Tapped -> tappedSize
    ShownImage.Nothing -> null
}

/** The test tag of the picture a gallery page draws, so a test can tell which of the two loads is on screen. */
internal fun imageViewerImageTag(shown: ShownImage): String = "imageViewerImage.${shown.name}"
