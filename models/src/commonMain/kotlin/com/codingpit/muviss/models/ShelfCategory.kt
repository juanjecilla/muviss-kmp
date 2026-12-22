package com.codingpit.muviss.models

/**
 * What kind of Discover shelf it is (EPIC 54). People switch a category off, not a single shelf (EPIC 56, #1134).
 * [key] is its name in the published Lineup.
 */
enum class ShelfCategory(val key: String) {
    SEASONAL("seasonal"),
    EDITORIAL("editorial"),
    SPOTLIGHT("spotlight"),
    CHARTS("charts"),
    FOR_YOU("forYou"),
    GENRES("genres"),
    POPULAR("popular"),
}
