package com.codingpit.muviss.core.designsystem.genre

import com.codingpit.muviss.core.designsystem.generated.resources.Res
import com.codingpit.muviss.core.designsystem.generated.resources.genre_10402
import com.codingpit.muviss.core.designsystem.generated.resources.genre_10749
import com.codingpit.muviss.core.designsystem.generated.resources.genre_10751
import com.codingpit.muviss.core.designsystem.generated.resources.genre_10752
import com.codingpit.muviss.core.designsystem.generated.resources.genre_10759
import com.codingpit.muviss.core.designsystem.generated.resources.genre_10762
import com.codingpit.muviss.core.designsystem.generated.resources.genre_10763
import com.codingpit.muviss.core.designsystem.generated.resources.genre_10764
import com.codingpit.muviss.core.designsystem.generated.resources.genre_10765
import com.codingpit.muviss.core.designsystem.generated.resources.genre_10766
import com.codingpit.muviss.core.designsystem.generated.resources.genre_10767
import com.codingpit.muviss.core.designsystem.generated.resources.genre_10768
import com.codingpit.muviss.core.designsystem.generated.resources.genre_10770
import com.codingpit.muviss.core.designsystem.generated.resources.genre_12
import com.codingpit.muviss.core.designsystem.generated.resources.genre_14
import com.codingpit.muviss.core.designsystem.generated.resources.genre_16
import com.codingpit.muviss.core.designsystem.generated.resources.genre_18
import com.codingpit.muviss.core.designsystem.generated.resources.genre_27
import com.codingpit.muviss.core.designsystem.generated.resources.genre_28
import com.codingpit.muviss.core.designsystem.generated.resources.genre_35
import com.codingpit.muviss.core.designsystem.generated.resources.genre_36
import com.codingpit.muviss.core.designsystem.generated.resources.genre_37
import com.codingpit.muviss.core.designsystem.generated.resources.genre_53
import com.codingpit.muviss.core.designsystem.generated.resources.genre_80
import com.codingpit.muviss.core.designsystem.generated.resources.genre_878
import com.codingpit.muviss.core.designsystem.generated.resources.genre_9648
import com.codingpit.muviss.core.designsystem.generated.resources.genre_99
import com.codingpit.muviss.core.designsystem.text.UiText
import org.jetbrains.compose.resources.StringResource

/**
 * The name a TMDB genre shows as in the app's language (#1882). TMDB answers in the metadata language, and its
 * Spanish catalogue leaves several TV genres in English ("Kids", "Sci-Fi & Fantasy"), so Settings and Discover
 * showed English while the first-run page showed Spanish. Every genre the app offers has a string here, keyed by
 * TMDB's id. A shared id has the same name for movies and TV, so one table serves both.
 *
 * An id outside the table keeps the name TMDB supplied: the table is a fixed set and a new genre degrades to
 * TMDB's wording rather than to nothing.
 */
fun genreName(id: String, tmdbName: String): UiText {
    val resource = NAMES[id] ?: return UiText.Raw(tmdbName)
    return UiText.Resource(resource)
}

private val NAMES: Map<String, StringResource> = mapOf(
    "28" to Res.string.genre_28,
    "12" to Res.string.genre_12,
    "16" to Res.string.genre_16,
    "35" to Res.string.genre_35,
    "80" to Res.string.genre_80,
    "99" to Res.string.genre_99,
    "18" to Res.string.genre_18,
    "10751" to Res.string.genre_10751,
    "14" to Res.string.genre_14,
    "36" to Res.string.genre_36,
    "27" to Res.string.genre_27,
    "10402" to Res.string.genre_10402,
    "9648" to Res.string.genre_9648,
    "10749" to Res.string.genre_10749,
    "878" to Res.string.genre_878,
    "10770" to Res.string.genre_10770,
    "53" to Res.string.genre_53,
    "10752" to Res.string.genre_10752,
    "37" to Res.string.genre_37,
    "10759" to Res.string.genre_10759,
    "10762" to Res.string.genre_10762,
    "10763" to Res.string.genre_10763,
    "10764" to Res.string.genre_10764,
    "10765" to Res.string.genre_10765,
    "10766" to Res.string.genre_10766,
    "10767" to Res.string.genre_10767,
    "10768" to Res.string.genre_10768,
)
