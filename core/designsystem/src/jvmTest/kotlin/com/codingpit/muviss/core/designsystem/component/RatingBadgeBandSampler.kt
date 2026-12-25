package com.codingpit.muviss.core.designsystem.component

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.graphics.toArgb

/** What a rendered pill's central band shows: the text ink, and the backdrops the text sits on. */
internal data class BadgeBand(
    val ink: Color,
    /** The lightest backdrop tone that covers enough of the band: the worst case for the text. */
    val lightest: Color,
    /** The darkest backdrop tone that covers enough of the band. */
    val darkest: Color,
)

/** Exact-colour dominance, as used for the synthetic backdrops (flat fills, so no window is needed). */
internal const val SYNTHETIC_DOMINANT_SHARE = 0.05

/** Window width for the synthetic backdrops: flat fills are one exact level, so the window is one level wide. */
internal const val SYNTHETIC_WINDOW_LEVELS = 1

/** Window width for photographs (#1122): eight levels, the same width the fixed buckets had at shift 3. */
internal const val PHOTO_WINDOW_LEVELS = 8

/** Photographs need a tone to cover 2% of the band; see docs/ACCESSIBILITY.md "Sampling rule check". */
internal const val PHOTO_DOMINANT_SHARE = 0.02

/**
 * Samples the pill's central band from rendered pixels with a sliding window in RGB (#1122).
 *
 * The band is the middle of the pill, which lies wholly inside its rounded ends, so no backdrop outside the
 * pill is read by mistake. The ink is the brightest pixel in the band: the glyph ink, the palest thing drawn there.
 *
 * A backdrop tone is a pixel [p] whose [windowLevels]-wide box, `p.c - windowLevels + 1 .. p.c` on each of red,
 * green and blue, holds at least [dominantShare] of the band. The box slides: it is anchored at every pixel rather
 * than on fixed buckets, so no grid edge can split a patch. The lightest such [p] (by WCAG luminance) is the
 * reading, and it is a real pixel, so it is at most `windowLevels - 1` levels per channel under the true lightest
 * tone that covers the share. The darkest is the mirror image: a [p] whose upward box, `p.c .. p.c + windowLevels - 1`
 * on each channel, holds the share, and the darkest such [p] is read.
 *
 * The box is in three dimensions on purpose. Glyph anti-aliasing is ink mixed into a backdrop, so its pixels lie on
 * a line in colour space and rarely fill a box; projected onto luminance they stack up and are counted as backdrop
 * (measured: 184 against a true 120). Pixels inside the ink's own box are never counted, so the glyph is not backdrop.
 *
 * [windowLevels] of 1 is exact-colour dominance: a backdrop is a colour that covers the share.
 *
 * [ink] is the glyph colour. It defaults to the brightest pixel, which is the ink behind the scrim; a grid with no scrim
 * passes the ink it drew, because there a backdrop can be brighter than the ink. The default stays measured on purpose
 * (#1310): the tests over a rendered badge then check the colour that was really drawn, not the token that should have
 * been. It is only valid for a scrimmed band; any other caller must pass [ink].
 *
 * Cost is quadratic in the band (`band.size` candidates, each counting `band.size` pixels). It runs in tests only;
 * no app card samples. The per-call time is measured in the synthetic grid and recorded in docs/ACCESSIBILITY.md.
 */
internal fun sampleBadgeBand(
    pixels: PixelMap,
    windowLevels: Int = SYNTHETIC_WINDOW_LEVELS,
    dominantShare: Double = SYNTHETIC_DOMINANT_SHARE,
    ink: Color? = null,
): BadgeBand {
    require(windowLevels in 1..256) { "window must be 1..256 levels, was $windowLevels" }
    val height = pixels.height
    // Stadium-shaped pill: the rounded ends have radius height/2, so this band is inside it.
    val band = (height / 2 until pixels.width - height / 2).flatMap { x ->
        (0 until height).map { y -> pixels[x, y] }
    }
    // The pill is always under the 70% scrim, so its brightest pixel is the amber ink. A synthetic backdrop with no
    // scrim can be brighter than the ink, so the grid passes the known ink instead of measuring it.
    val inkColor = ink ?: band.maxBy { wcagRelativeLuminance(it) }
    val inkArgb = inkColor.toArgb()
    val minCount = band.size * dominantShare
    val argb = IntArray(band.size) { band[it].toArgb() }
    val counted = argb.filterNot { inBox(it, inkArgb, windowLevels) }.toIntArray()

    var lightest: Int? = null
    var darkest: Int? = null
    val candidates = argb.distinct().filterNot { inBox(it, inkArgb, windowLevels) }
    for (candidate in candidates) {
        val luminance = wcagRelativeLuminance(Color(candidate))
        // The lightest is qualified by the box below the candidate, the darkest by the mirrored box above it.
        if (counted.count { inBox(it, candidate, windowLevels) } >= minCount) {
            if (lightest == null || luminance > wcagRelativeLuminance(Color(lightest))) lightest = candidate
        }
        if (counted.count { inBoxAbove(it, candidate, windowLevels) } >= minCount) {
            if (darkest == null || luminance < wcagRelativeLuminance(Color(darkest))) darkest = candidate
        }
    }
    val light = lightest ?: throw IllegalArgumentException(
        "no backdrop tone covers ${dominantShare * 100}% of the pill's band, so it cannot be sampled",
    )
    // Unlike the lightest, the darkest is not guaranteed by the lightest's box: in three dimensions the componentwise
    // minimum of a box need not be a pixel, so a share can sit in a downward box with no upward box holding it.
    val dark = darkest ?: throw IllegalArgumentException(
        "no backdrop tone covers ${dominantShare * 100}% of the pill's band from above, so the darkest cannot be sampled",
    )
    return BadgeBand(
        ink = inkColor,
        lightest = Color(light),
        darkest = Color(dark),
    )
}

/** True when [q] lies in the box that [p] anchors: each channel of q is within `windowLevels - 1` below p's. */
private fun inBox(q: Int, p: Int, windowLevels: Int): Boolean {
    val span = windowLevels - 1
    return channel(q, 16) in (channel(p, 16) - span)..channel(p, 16) &&
        channel(q, 8) in (channel(p, 8) - span)..channel(p, 8) &&
        channel(q, 0) in (channel(p, 0) - span)..channel(p, 0)
}

/** True when [q] lies in the mirrored box that [p] anchors: each channel of q is within `windowLevels - 1` above p's. */
private fun inBoxAbove(q: Int, p: Int, windowLevels: Int): Boolean {
    val span = windowLevels - 1
    return channel(q, 16) in channel(p, 16)..(channel(p, 16) + span) &&
        channel(q, 8) in channel(p, 8)..(channel(p, 8) + span) &&
        channel(q, 0) in channel(p, 0)..(channel(p, 0) + span)
}

private fun channel(argb: Int, shift: Int): Int = argb shr shift and 0xFF
