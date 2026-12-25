package com.codingpit.muviss.feature.search.ui

import androidx.compose.ui.geometry.Size
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** #998: when a gallery page asks for the original file, and what it draws once that file has loaded. */
class GalleryOriginalTest {

    @Test
    fun not_wanted_below_the_threshold_and_not_latched() {
        assertFalse(wantsOriginal(userZoom = 1f, latched = false))
        assertFalse(wantsOriginal(userZoom = 1.99f, latched = false))
    }

    @Test
    fun wanted_at_the_threshold_and_beyond() {
        assertTrue(wantsOriginal(userZoom = ORIGINAL_ZOOM_THRESHOLD, latched = false))
        assertTrue(wantsOriginal(userZoom = 4f, latched = false))
    }

    @Test
    fun stays_wanted_once_latched_even_zoomed_back_out() {
        assertTrue(wantsOriginal(userZoom = 1f, latched = true))
    }

    @Test
    fun w1280_and_w780_map_to_original() {
        assertEquals("https://image.tmdb.org/t/p/original/abc.jpg", originalUrlOf("https://image.tmdb.org/t/p/w1280/abc.jpg"))
        assertEquals("https://image.tmdb.org/t/p/original/abc.jpg", originalUrlOf("https://image.tmdb.org/t/p/w780/abc.jpg"))
    }

    @Test
    fun a_url_already_at_original_has_no_original_to_load() {
        assertNull(originalUrlOf("https://image.tmdb.org/t/p/original/abc.jpg"))
    }

    @Test
    fun original_replaces_the_placeholder_once_loaded() {
        assertEquals(ShownImage.Original, shownImage(replacesSeed = false, replacementLoaded = true, tappedLoaded = false, originalLoaded = true))
        assertEquals(ShownImage.Original, shownImage(replacesSeed = true, replacementLoaded = false, tappedLoaded = true, originalLoaded = true))
    }

    @Test
    fun placeholder_stays_on_screen_while_the_original_loads() {
        assertEquals(ShownImage.Replacement, shownImage(replacesSeed = false, replacementLoaded = true, tappedLoaded = false, originalLoaded = false))
    }

    @Test
    fun original_size_is_reported_only_when_original_is_drawn() {
        val originalSize = Size(3840f, 2160f)
        assertEquals(originalSize, shownSize(ShownImage.Original, Size(1280f, 720f), null, originalSize))
        assertEquals(Size(1280f, 720f), shownSize(ShownImage.Replacement, Size(1280f, 720f), null, originalSize))
    }
}
