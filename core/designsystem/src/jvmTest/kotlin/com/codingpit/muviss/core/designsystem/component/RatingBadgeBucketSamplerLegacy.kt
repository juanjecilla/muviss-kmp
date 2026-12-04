package com.codingpit.muviss.core.designsystem.component

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.graphics.toArgb

/**
 * The pre-#1122 fixed-bucket rule, kept only so the synthetic grid can print it beside the sliding-window
 * sampler. Nothing in the app or in the assertions uses it; it is the "before" column of docs/ACCESSIBILITY.md.
 */
internal data class LegacyBadgeBand(
    val ink: Color,
    val lightest: Color,
    val darkest: Color,
)

internal fun sampleBadgeBandBuckets(
    pixels: PixelMap,
    bucketShift: Int = 0,
    dominantShare: Double = SYNTHETIC_DOMINANT_SHARE,
): LegacyBadgeBand {
    val height = pixels.height
    // Stadium-shaped pill: the rounded ends have radius height/2, so this band is inside it.
    val band = (height / 2 until pixels.width - height / 2).flatMap { x ->
        (0 until height).map { y -> pixels[x, y] }
    }
    val ink = band.maxBy { wcagRelativeLuminance(it) }
    val inkBucket = bucketOf(ink, bucketShift)
    val minCount = band.size * dominantShare
    val backdrops = band
        .groupBy { bucketOf(it, bucketShift) }
        .filterKeys { it != inkBucket }
        .values
        .filter { it.size >= minCount }
        .map { bucket -> bucket.sortedBy { wcagRelativeLuminance(it) }[bucket.size / 2] }
    require(backdrops.isNotEmpty()) {
        "no backdrop tone covers ${dominantShare * 100}% of the pill's band, so it cannot be sampled"
    }
    return LegacyBadgeBand(
        ink = ink,
        lightest = backdrops.maxBy { wcagRelativeLuminance(it) },
        darkest = backdrops.minBy { wcagRelativeLuminance(it) },
    )
}

private fun bucketOf(color: Color, shift: Int): Int {
    val argb = color.toArgb()
    val r = (argb shr 16 and 0xFF) shr shift
    val g = (argb shr 8 and 0xFF) shr shift
    val b = (argb and 0xFF) shr shift
    return (r shl 16) or (g shl 8) or b
}
