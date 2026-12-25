package com.codingpit.muviss.core.designsystem.component

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.graphics.toArgb
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Checks the photograph sampling rule of [sampleBadgeBand] (sliding window of [PHOTO_WINDOW_LEVELS] levels, 2%
 * share, #1122) against a synthetic band with known backdrop tones and glyph anti-aliasing. The fixed-bucket rule it
 * replaced ([sampleBadgeBandBuckets], shift 3) is printed beside it in the grid, and it fails the assertions below.
 * No picture is involved: the band is built pixel by pixel, so every backdrop tone is known and the rule's error can
 * be read off.
 *
 * The band stands in for a photograph under the badge: a horizontal gradient (40 to 120 levels) plus per-pixel grain,
 * with anti-aliased glyph pixels (ink mixed into the backdrop at a coverage of 0.2 to 0.8) scattered over it. A
 * "patch" is a light highlight of one tone with the same grain, covering a set fraction of the band; it is what the
 * rule has to count.
 *
 * Two errors matter, and they point opposite ways:
 * - a glyph edge counted as backdrop makes the sampled tone lighter than the true one (the text looks worse than it
 *   is: conservative);
 * - a light patch the rule does not count makes the sampled tone darker than the true one (the text looks better than
 *   it is: not conservative, and the one that can hide a failure).
 *
 * Tones are gray levels 0..255; a sampled tone is compared by its red channel. The grid's results are recorded in
 * docs/ACCESSIBILITY.md ("Sampling rule check").
 */
class RatingBadgeSamplingRuleTest {

    @Test
    fun the_sampling_grid_is_printed_for_the_record() {
        println(table())
    }

    @Test
    fun a_grainy_backdrop_without_a_patch_is_read_within_one_window_below_its_lightest_tone() {
        for (grain in GRAIN_TABLE) {
            val band = SyntheticBand(grain = grain, patchFraction = 0.0)
            val sampled = sampleBadgeBand(band.pixels, windowLevels = PHOTO_WINDOW_LEVELS, dominantShare = PHOTO_SHARE, ink = INK)
            val under = band.trueLightestLevel - level(sampled.lightest)
            assertTrue(
                under in 0 until PHOTO_WINDOW_LEVELS,
                "grain $grain: sampled tone ${level(sampled.lightest)} is $under levels under the true " +
                    "lightest ${band.trueLightestLevel}; the window allows 0 to ${PHOTO_WINDOW_LEVELS - 1}",
            )
        }
    }

    @Test
    fun a_glyph_edge_is_never_read_lighter_than_the_true_backdrop() {
        for (patch in PATCH_TABLE) {
            for (grain in GRAIN_TABLE) {
                val band = SyntheticBand(grain = grain, patchFraction = patch)
                val sampled = sampleBadgeBand(band.pixels, windowLevels = PHOTO_WINDOW_LEVELS, dominantShare = PHOTO_SHARE, ink = INK)
                assertTrue(
                    level(sampled.lightest) <= band.trueLightestLevel,
                    "grain $grain, patch ${patch * 100}%: sampled tone ${level(sampled.lightest)} is lighter than the " +
                        "true lightest backdrop ${band.trueLightestLevel}, so a glyph edge was counted as backdrop",
                )
            }
        }
    }

    @Test
    fun a_patch_the_truth_counts_is_found_within_one_window_at_every_grain() {
        for (patch in listOf(0.02, 0.03, 0.05)) {
            for (grain in GRAIN_TABLE) {
                val band = SyntheticBand(grain = grain, patchFraction = patch)
                val sampled = sampleBadgeBand(band.pixels, windowLevels = PHOTO_WINDOW_LEVELS, dominantShare = PHOTO_SHARE, ink = INK)
                if (band.trueLightestLevel < PATCH_FOUND_LEVEL) continue
                assertTrue(
                    level(sampled.lightest) >= band.trueLightestLevel - (PHOTO_WINDOW_LEVELS - 1),
                    "grain $grain, patch ${patch * 100}%: the truth counts the $PATCH_TONE patch at " +
                        "${band.trueLightestLevel}, but the sampler read ${level(sampled.lightest)}",
                )
            }
        }
    }

    /**
     * The darkest anchor is qualified by the mirrored upward box (`c .. c + windowLevels - 1`), not the downward one.
     * Here black covers 16 of 800 cells only through the box above it (black and gray7 together), and the downward
     * box at gray7 holds the same 16, so counting downward wrongly picks gray7 as darkest.
     */
    @Test
    fun the_darkest_tone_is_qualified_by_the_upward_window_so_a_lower_anchor_can_win() {
        val cells = IntArray(BAND_WIDTH * BAND_HEIGHT) { Color.Black.toArgb() }
        var next = 0
        fun put(argb: Int, count: Int) = repeat(count) { cells[bandIndex(next++)] = argb }
        put(Color(0xFF000000).toArgb(), 8)
        put(Color(0xFF070707).toArgb(), 8)
        put(Color(0xFF282828).toArgb(), 700)
        put(INK.toArgb(), 84)
        check(next == BAND_CELLS)
        val pixels = PixelMap(cells, width = BAND_WIDTH, height = BAND_HEIGHT, bufferOffset = 0, stride = BAND_WIDTH)

        val sampled = sampleBadgeBand(pixels, windowLevels = PHOTO_WINDOW_LEVELS, dominantShare = PHOTO_SHARE, ink = INK)

        assertTrue(
            level(sampled.darkest) == 0,
            "darkest read ${level(sampled.darkest)}; the upward box at black holds 16 of $BAND_CELLS cells, so it is black",
        )
        assertTrue(level(sampled.lightest) == 40, "lightest read ${level(sampled.lightest)}, expected 40")
    }

    /**
     * The sampler's default takes the brightest pixel as the ink, which holds only under the scrim (#1310). Without
     * one, a patch brighter than the ink must still be counted as backdrop, so the caller passes the ink it drew.
     */
    @Test
    fun a_patch_brighter_than_the_ink_is_counted_when_the_ink_is_passed() {
        val cells = IntArray(BAND_WIDTH * BAND_HEIGHT) { Color.Black.toArgb() }
        var next = 0
        fun put(argb: Int, count: Int) = repeat(count) { cells[bandIndex(next++)] = argb }
        put(BRIGHT_PATCH.toArgb(), 24)
        put(Color(0xFF282828).toArgb(), 692)
        put(INK.toArgb(), 84)
        check(next == BAND_CELLS)
        check(wcagRelativeLuminance(BRIGHT_PATCH) > wcagRelativeLuminance(INK))
        val pixels = PixelMap(cells, width = BAND_WIDTH, height = BAND_HEIGHT, bufferOffset = 0, stride = BAND_WIDTH)

        val told = sampleBadgeBand(pixels, windowLevels = PHOTO_WINDOW_LEVELS, dominantShare = PHOTO_SHARE, ink = INK)
        val measured = sampleBadgeBand(pixels, windowLevels = PHOTO_WINDOW_LEVELS, dominantShare = PHOTO_SHARE)

        assertEquals(BRIGHT_PATCH, told.lightest)
        // The default on the same band takes the patch for the ink, and then reads the real ink as backdrop.
        assertEquals(BRIGHT_PATCH, measured.ink)
        assertEquals(INK, measured.lightest)
    }

    /** The column-major index of the band's [n]th cell, so cells fill the band columns in order. */
    private fun bandIndex(n: Int): Int {
        val inset = BAND_HEIGHT / 2
        val x = inset + n / BAND_HEIGHT
        val y = n % BAND_HEIGHT
        return y * BAND_WIDTH + x
    }

    private fun table(): String = buildString {
        appendLine("SAMPLING RULE, synthetic band (gradient 40..120 + grain, glyph AA ${GLYPH_SHARE * 100}%, patch tone $PATCH_TONE)")
        appendLine("truth = lightest tone covered by a $TRUTH_WINDOW_LEVELS-level window holding the row's share, glyph pixels excluded")
        appendLine("miss = truth finds the patch (>= $PATCH_FOUND_LEVEL) but the sampler does not; over = sampler reads above truth")
        appendLine("rule    width share grain patch sampled true   note")
        for (share in listOf(0.02, 0.05)) {
            for (grain in GRAIN_TABLE) {
                for (patch in PATCH_TABLE) {
                    val band = SyntheticBand(grain = grain, patchFraction = patch)
                    for (width in WIDTH_TABLE) {
                        appendLine(
                            row(head("sliding", width, share, grain, patch), band.trueLightestLevel(share)) {
                                level(sampleBadgeBand(band.pixels, windowLevels = width, dominantShare = share, ink = INK).lightest)
                            },
                        )
                    }
                    appendLine(
                        row(head("buckets", PHOTO_WINDOW_LEVELS, share, grain, patch), band.trueLightestLevel(share)) {
                            level(sampleBadgeBandBuckets(band.pixels, bucketShift = 3, dominantShare = share).lightest)
                        },
                    )
                }
            }
        }
        val timed = SyntheticBand(grain = 8, patchFraction = 0.03).pixels
        val slidingMs = timeMs { sampleBadgeBand(timed, windowLevels = PHOTO_WINDOW_LEVELS, dominantShare = PHOTO_SHARE, ink = INK) }
        val bucketsMs = timeMs { sampleBadgeBandBuckets(timed, bucketShift = 3, dominantShare = PHOTO_SHARE) }
        appendLine("cost per band, JVM test only (800 px, 2%, width 8): sliding $slidingMs ms, buckets $bucketsMs ms")
    }

    /** Mean wall time of [block] over warm runs. The band is built outside the timed region. */
    private fun timeMs(block: () -> Unit): String {
        repeat(3) { block() }
        val runs = 20
        val started = System.nanoTime()
        repeat(runs) { block() }
        return "%.2f".format((System.nanoTime() - started) / runs / 1_000_000.0)
    }

    private fun head(rule: String, width: Int, share: Double, grain: Int, patch: Double): String = "%-7s %-5d %-5s %-5d %-5s ".format(rule, width, "%.0f%%".format(share * 100), grain, "%.0f%%".format(patch * 100))

    private fun row(head: String, truth: Int, sample: () -> Int): String {
        val sampled = runCatching(sample)
        return head + sampled.fold(
            onSuccess = { level ->
                val note = when {
                    truth >= PATCH_FOUND_LEVEL && level < PATCH_FOUND_LEVEL -> "miss"
                    level > truth -> "over"
                    else -> ""
                }
                "%-7d %-6d %s".format(level, truth, note)
            },
            onFailure = { "%-7s %-6d".format("no tone", truth) },
        )
    }

    private fun level(c: Color): Int = Math.round(c.red * 255f)

    /**
     * The brightest level l such that at least [minCount] non-glyph cells lie in [l - TRUTH_WINDOW_LEVELS + 1, l], and l
     * itself is an actual backdrop level (its bin is not empty). This is the tone a perfect reader of "a tone covering
     * the share" would report; a single bright outlier pixel does not count, because text does not sit on one pixel.
     * Without the non-empty requirement, the window's top edge could be a level no backdrop pixel has, which would
     * overstate the truth by up to a window.
     */
    private fun lightestCovering(backdrop: IntArray, glyph: BooleanArray, minCount: Double): Int {
        val histogram = IntArray(256)
        for (i in backdrop.indices) if (!glyph[i] && isInBand(i)) histogram[backdrop[i]]++
        for (l in 255 downTo 0) {
            if (histogram[l] == 0) continue
            var count = 0
            for (v in maxOf(0, l - TRUTH_WINDOW_LEVELS + 1)..l) count += histogram[v]
            if (count >= minCount) return l
        }
        return 0
    }

    private fun isInBand(i: Int): Boolean {
        val x = i % BAND_WIDTH
        return x >= BAND_HEIGHT / 2 && x < BAND_WIDTH - BAND_HEIGHT / 2
    }

    private companion object {
        const val PHOTO_SHARE = 0.02

        /** The truth's own window, pinned: the fixed-bucket width the grid was first measured with (#627). */
        const val TRUTH_WINDOW_LEVELS = 8
        const val PATCH_TONE = 200

        /** A sampled tone at or above this counts the patch: it is the patch, not the gradient (max 120 + grain). */
        const val PATCH_FOUND_LEVEL = 180

        const val GLYPH_SHARE = 0.15
        const val BAND_WIDTH = 60
        const val BAND_HEIGHT = 20
        const val BAND_CELLS = (BAND_WIDTH - BAND_HEIGHT) * BAND_HEIGHT
        const val SEED = 627
        val GRAIN_TABLE = listOf(0, 4, 8)
        val PATCH_TABLE = listOf(0.0, 0.01, 0.02, 0.03, 0.05)
        val WIDTH_TABLE = listOf(1, 4, 8, 16)
        val INK: Color = Color(0xFFFFCB6B)
        val BRIGHT_PATCH: Color = Color(0xFFE6E6E6)
    }

    /**
     * The pill's band as a [PixelMap]. The sampler reads columns `height/2 until width - height/2`; the ends are
     * outside it, so they are left black. Ink is mixed into glyph pixels. [trueLightestLevel] is the lightest
     * backdrop level outside the glyphs, which is what a perfect sampler would report.
     */
    private inner class SyntheticBand(grain: Int, patchFraction: Double) {
        val pixels: PixelMap

        /** The lightest tone that covers [PHOTO_SHARE] of the band, the value the sampler should report. */
        val trueLightestLevel: Int

        private val backdrop: IntArray
        private val glyph: BooleanArray

        /** The truth at another share, for the grid's 5% rows. */
        fun trueLightestLevel(share: Double): Int = lightestCovering(backdrop, glyph, minCount = BAND_CELLS * share)

        init {
            val random = Random(SEED)
            val inset = BAND_HEIGHT / 2
            val bandColumns = BAND_WIDTH - 2 * inset
            val cells = BAND_WIDTH * BAND_HEIGHT
            val backdrop = IntArray(cells)
            val glyph = BooleanArray(cells)
            this.backdrop = backdrop
            this.glyph = glyph
            val coverage = DoubleArray(cells)
            // The patch is whole columns from the band's right end, so it is one contiguous area.
            val patchCells = (bandColumns * BAND_HEIGHT * patchFraction).toInt()
            var patchLeft = patchCells
            for (x in BAND_WIDTH - inset - 1 downTo inset) {
                for (y in 0 until BAND_HEIGHT) {
                    val i = y * BAND_WIDTH + x
                    val inPatch = patchLeft > 0
                    if (inPatch) patchLeft--
                    val base = if (inPatch) PATCH_TONE else 40 + (80 * (x - inset)) / (bandColumns - 1)
                    backdrop[i] = (base + random.nextInt(-grain, grain + 1)).coerceIn(0, 255)
                    if (random.nextDouble() < GLYPH_SHARE) {
                        glyph[i] = true
                        coverage[i] = 0.2 + 0.6 * random.nextDouble()
                    }
                }
            }
            trueLightestLevel = lightestCovering(backdrop, glyph, minCount = BAND_CELLS * PHOTO_SHARE)
            val argb = IntArray(cells)
            for (i in 0 until cells) {
                val a = if (glyph[i]) coverage[i].toFloat() else 0f
                val bg = backdrop[i] / 255f
                argb[i] = Color(
                    red = bg * (1 - a) + INK.red * a,
                    green = bg * (1 - a) + INK.green * a,
                    blue = bg * (1 - a) + INK.blue * a,
                ).toArgb()
            }
            // Columns outside the sampler's band stay black, as the rounded ends of a pill do.
            for (y in 0 until BAND_HEIGHT) {
                for (x in 0 until inset) {
                    argb[y * BAND_WIDTH + x] = Color.Black.toArgb()
                    argb[y * BAND_WIDTH + BAND_WIDTH - 1 - x] = Color.Black.toArgb()
                }
            }
            pixels = PixelMap(argb, width = BAND_WIDTH, height = BAND_HEIGHT, bufferOffset = 0, stride = BAND_WIDTH)
        }
    }
}
