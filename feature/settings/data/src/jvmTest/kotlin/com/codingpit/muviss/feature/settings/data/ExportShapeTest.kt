@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package com.codingpit.muviss.feature.settings.data

import kotlinx.serialization.descriptors.elementNames
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The companion tripwire to `:core:sync`'s `SyncChangeSetShapeTest`.
 *
 * The export is a person's own backup, which is why it carries rewatch
 * history that sync does not. The episode catalog is still excluded, and for
 * a different reason than sync's: it is not theirs to back up. Every row in
 * it can be refetched from TMDB, and including it would inflate an export by
 * an order of magnitude with data the importing install would overwrite on
 * first refresh anyway (ADR 0015).
 *
 * The Discover caches (`discoverCache`, #724, and `forYouCache`, #785) are in
 * the same family and are left out for the same reason. The exact field list
 * below is what keeps them out, and a restore never writes them.
 */
class ExportShapeTest {

    @Test
    fun `the export covers exactly the user's own data`() {
        assertEquals(
            listOf(
                "formatVersion", "appVersion", "exportedAtEpochMs", "collection", "progress", "triage", "plays",
                "snoozes", "lists", "listEntries", "profile", "settings", "tasteProfile", "mutedGenreChoice", "mutedGenres",
            ),
            MuvissDataExport.serializer().descriptor.elementNames.toList(),
            "the episode catalog is TMDB's data cached locally, not the user's — see ADR 0015",
        )
    }

    /**
     * #902 and #790 added two fields to a triage decision. Both default, so the checked-in v1 fixture still
     * parses; this pins their names, which a backup written by a later build must carry.
     */
    @Test
    fun `a triage decision exports the entry stamp and the ticks its verdict wrote`() {
        assertEquals(
            listOf(
                "mediaId", "mediaType", "verdict", "title", "posterUrl", "decidedAtEpochMs", "updatedAtEpochMs",
                "resolved", "createdEntry", "entryAddedAtEpochMs", "tickedEpisodeIds", "deleted",
            ),
            TriageDecisionExport.serializer().descriptor.elementNames.toList(),
        )
    }

    @Test
    fun `a viewing exports the rewatch mark and whether the merge removed it`() {
        assertEquals(
            listOf("episodeId", "mediaId", "watchedAtEpochMs", "updatedAtEpochMs", "rewatch", "merged", "removedAtEpochMs", "deleted"),
            EpisodePlayExport.serializer().descriptor.elementNames.toList(),
        )
    }

    /**
     * #565: the TMDB genre ids of a library entry. Defaulted, so a backup from before it parses and restores with
     * no ids (the mapping then falls back to the names). It sits before the tombstone, which must stay last.
     */
    @Test
    fun `a library entry exports its genre ids as a defaulted field before its tombstone`() {
        val descriptor = CollectionEntryExport.serializer().descriptor
        val index = descriptor.getElementIndex("genreIds")
        assertTrue(index >= 0, "genreIds is exported")
        assertTrue(descriptor.isElementOptional(index), "an older backup has no genreIds and must still parse")
        assertEquals("deleted", descriptor.elementNames.last())
    }

    /**
     * #1074: these carry their tombstones, so a backup can remove a row a device still holds. Each one's `deleted`
     * is the last field and defaults, which is what keeps a backup from before it parsing.
     */
    @Test
    fun `removable rows export their tombstone as the last, defaulted field`() {
        assertEquals("deleted", CollectionEntryExport.serializer().descriptor.elementNames.last())
        assertEquals("deleted", EpisodePlayExport.serializer().descriptor.elementNames.last())
        assertEquals("deleted", TriageSnoozeExport.serializer().descriptor.elementNames.last())
        assertEquals("deleted", MediaListExport.serializer().descriptor.elementNames.last())
        assertEquals("deleted", ListEntryExport.serializer().descriptor.elementNames.last())
    }

    @Test
    fun `the display preferences group is exported with its one stamp`() {
        assertEquals(
            listOf(
                "theme", "language", "region", "animationsEnabled", "triageDeckAnimations", "tickAnimations",
                "triageControlScheme", "triageSnoozePeriod", "triageSnoozePlacement", "mutedGenres", "mutedGenresInSearch",
                "displayPreferencesUpdatedAtEpochMs",
            ),
            SettingsExport.serializer().descriptor.elementNames.toList(),
        )
    }
}
