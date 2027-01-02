package com.codingpit.muviss.core.sync

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * One change-log slice covering every table [SyncEngine] replicates —
 * mirrors `collectionEntry` / `episodeProgress` / `mediaList` / `listEntry` /
 * `triageDecision` / `triageSnooze` / `episodePlay`
 * (see `core/database`'s `.sq` files) minus device-local-only columns.
 * [SyncBackend.push] sends a set of local dirty rows; [SyncBackend.pull]
 * delivers remote rows as pages, each a set holding one table's rows. `@Serializable`
 * with snake_case [SerialName]s because [SupabaseSyncBackend] sends these
 * directly as PostgREST JSON bodies — see docs/SYNC.md for the table
 * schema each field maps to.
 */
@Serializable
data class SyncChangeSet(
    val collectionEntries: List<CollectionEntryChange> = emptyList(),
    val episodeProgress: List<EpisodeProgressChange> = emptyList(),
    val mediaLists: List<MediaListChange> = emptyList(),
    val listEntries: List<ListEntryChange> = emptyList(),
    val triageDecisions: List<TriageDecisionChange> = emptyList(),
    val triageSnoozes: List<TriageSnoozeChange> = emptyList(),
    val episodePlays: List<EpisodePlayChange> = emptyList(),
    val tasteProfileItems: List<TasteProfileItemChange> = emptyList(),
    /** Zero or one row: the account's Display Preferences group (ADR 0036, #643). */
    val displayPreferences: List<DisplayPreferencesChange> = emptyList(),
    /** One row per genre the person has decided about, tombstones included (ADR 0036, #644). */
    val mutedGenres: List<MutedGenreChange> = emptyList(),
    /** Zero or one row: the Muted Genres choice marker (ADR 0036, #644). */
    val mutedGenreChoices: List<MutedGenreChoiceChange> = emptyList(),
) {
    val isEmpty: Boolean
        get() = collectionEntries.isEmpty() && episodeProgress.isEmpty() && mediaLists.isEmpty() &&
            listEntries.isEmpty() && triageDecisions.isEmpty() && triageSnoozes.isEmpty() && episodePlays.isEmpty() &&
            tasteProfileItems.isEmpty() && displayPreferences.isEmpty() && mutedGenres.isEmpty() && mutedGenreChoices.isEmpty()

    val size: Int
        get() = collectionEntries.size + episodeProgress.size + mediaLists.size + listEntries.size +
            triageDecisions.size + triageSnoozes.size + episodePlays.size + tasteProfileItems.size +
            displayPreferences.size + mutedGenres.size + mutedGenreChoices.size
}

/**
 * Mirrors `collectionEntry` (`CollectionEntry.sq`). [notificationsMuted] is
 * deliberately absent — a per-device notification preference, not user
 * library data, so it never leaves the device (see ADR 0009).
 *
 * [revisitWillingness] and [coWatchPinned] are present for the opposite reason
 * (EPIC 41, ADR 0022): both are user-authored, like [favorite]/[rating]/[note],
 * so they belong to the library rather than to a device. [revisitWillingness]
 * is nullable and its null is meaningful — "never answered", as distinct from
 * "no" — which is exactly the case `explicitNulls = true` exists for
 * (`SupabasePostgrestClient`, ADR 0020): a key left out of a merge-duplicates
 * upsert is not written, so clearing an answer would never reach the server.
 *
 * [genreIds] (#565) is the comma-joined TMDB genre ids, like [genres]. It is written on add and carried by every push of the
 * row, but a pull never stores it: only the provider is trusted to set the ids (#1975), so a new row arrives without them
 * and a row this device already holds keeps its own. The server keeps a non-empty value against an empty write
 * (`collection_entry_genre_ids_keep`), so a device without ids erases nothing. An empty value means "not known", and readers
 * fall back to the names. It is still pushed for clients from before #1975, which read it.
 *
 * They carry defaults only so a pulled row from a server that predates the
 * column decodes; a locally built change always passes them.
 */
@Serializable
data class CollectionEntryChange(
    @SerialName("media_id") val mediaId: String,
    @SerialName("media_type") val mediaType: String,
    val title: String,
    @SerialName("poster_url") val posterUrl: String?,
    @SerialName("release_year") val releaseYear: Int?,
    @SerialName("production_status") val productionStatus: String,
    @SerialName("total_episodes") val totalEpisodes: Int,
    @SerialName("aired_episodes") val airedEpisodes: Int,
    val favorite: Boolean,
    val genres: String,
    @SerialName("runtime_minutes") val runtimeMinutes: Int?,
    @SerialName("added_at_epoch_ms") val addedAtEpochMs: Long,
    @SerialName("updated_at_epoch_ms") val updatedAtEpochMs: Long,
    val deleted: Boolean,
    val rating: Int?,
    val note: String?,
    @SerialName("revisit_willingness") val revisitWillingness: Boolean? = null,
    @SerialName("cowatch_pinned") val coWatchPinned: Boolean = false,
    @SerialName("genre_ids") val genreIds: String = "",
)

/**
 * Mirrors `episodeProgress` (`EpisodeProgress.sq`). No `deleted`: episode
 * ticks are idempotent booleans, never soft-deleted — un-ticking sets
 * [seen] back to false, that state change is itself what propagates (see
 * ADR 0009).
 */
@Serializable
data class EpisodeProgressChange(
    @SerialName("episode_id") val episodeId: String,
    @SerialName("media_id") val mediaId: String,
    @SerialName("season_number") val seasonNumber: Int,
    @SerialName("episode_number") val episodeNumber: Int,
    val seen: Boolean,
    @SerialName("updated_at_epoch_ms") val updatedAtEpochMs: Long,
)

/**
 * Mirrors `episodePlay` (`EpisodePlay.sq`, ADR 0011 as amended by ADR 0013).
 *
 * [id] is carried explicitly, unlike every other change type here whose key is
 * a natural column: a play's identity is derived
 * (`episodeId@watchedAtEpochMs`) precisely so it survives being recorded on a
 * second device, and sending it keeps the derivation in one place rather than
 * having every backend re-implement it.
 */
@Serializable
data class EpisodePlayChange(
    val id: String,
    @SerialName("episode_id") val episodeId: String,
    @SerialName("media_id") val mediaId: String,
    @SerialName("watched_at_epoch_ms") val watchedAtEpochMs: Long,
    @SerialName("updated_at_epoch_ms") val updatedAtEpochMs: Long,
    val deleted: Boolean,
    /** Recorded with "watched again" (#1680). Defaulted, so a row from a server without the column still decodes. */
    val rewatch: Boolean = false,
    /** A tombstone the near-duplicate merge wrote, which a later merge may take back (#1709). Defaulted like [rewatch]. */
    val merged: Boolean = false,
    /** When the person removed the viewing, kept apart from the stamp sync moves (#1709). Null: the stamp is that time. */
    @SerialName("removed_at_epoch_ms") val removedAtEpochMs: Long? = null,
)

/** Mirrors `mediaList` (`MediaList.sq`). */
@Serializable
data class MediaListChange(
    val id: String,
    val name: String,
    @SerialName("created_at_epoch_ms") val createdAtEpochMs: Long,
    @SerialName("updated_at_epoch_ms") val updatedAtEpochMs: Long,
    val deleted: Boolean,
)

/** Mirrors `listEntry` (`MediaList.sq`). */
@Serializable
data class ListEntryChange(
    @SerialName("list_id") val listId: String,
    @SerialName("media_id") val mediaId: String,
    @SerialName("added_at_epoch_ms") val addedAtEpochMs: Long,
    @SerialName("updated_at_epoch_ms") val updatedAtEpochMs: Long,
    val deleted: Boolean,
)

/**
 * Mirrors `triageDecision` (`TriageDecision.sq`, ADR 0010). Skipping a title
 * is user intent, not a device preference, so unlike
 * `collectionEntry.notificationsMuted` it does replicate: a title ruled on
 * from a phone must not come back around on a desktop, or the promise that
 * triage never asks twice only holds on one device.
 *
 * [resolved] rides along so a verdict whose side effects failed on one device
 * is still visible as incomplete on another. [createdEntry] rides along so undo
 * on another device takes back only what this verdict created (#767); it
 * defaults to true, the value every row written before the column has.
 */
@Serializable
data class TriageDecisionChange(
    @SerialName("media_id") val mediaId: String,
    @SerialName("media_type") val mediaType: String,
    val verdict: String,
    val title: String,
    @SerialName("poster_url") val posterUrl: String?,
    @SerialName("decided_at_epoch_ms") val decidedAtEpochMs: Long,
    val resolved: Boolean,
    @SerialName("updated_at_epoch_ms") val updatedAtEpochMs: Long,
    val deleted: Boolean,
    @SerialName("created_entry") val createdEntry: Boolean = true,
    // #902: the added-at stamp of the entry this verdict created, so undo on another device can tell whether
    // the entry is still that one. Null when the verdict created none, and when a build predates the column.
    @SerialName("entry_added_at_epoch_ms") val entryAddedAtEpochMs: Long? = null,
    // #790: the viewing ids the verdict wrote, comma-separated (an id has no comma). See TriageDecision.
    // Empty when a build predates the column, which makes undo on that device un-tick nothing.
    @SerialName("ticked_episode_ids") val tickedEpisodeIds: String = "",
)

/**
 * Mirrors `triageSnooze` (`TriageSnooze.sq`, ADR 0023). Postponing a title is
 * user intent for the same reason skipping one is, and replicates for the same
 * reason: being asked again on the desktop about something already postponed
 * on the phone is the failure, not the feature.
 *
 * Deliberately a separate change type rather than a `verdict` value on
 * [TriageDecisionChange]: a build that predates this table simply never asks
 * for it, whereas an unknown verdict on a table it *does* pull would be
 * counted as decided and dropped from every read at once.
 *
 * The card snapshot ([title]/[year]/[posterUrl]/[overview]) rides along
 * because the receiving device has to render the card when it comes due and
 * cannot cheaply re-derive it — see `TriageSnooze`.
 */
@Serializable
data class TriageSnoozeChange(
    @SerialName("media_id") val mediaId: String,
    @SerialName("media_type") val mediaType: String,
    val title: String,
    val year: Long?,
    @SerialName("poster_url") val posterUrl: String?,
    val overview: String?,
    @SerialName("snoozed_at_epoch_ms") val snoozedAtEpochMs: Long,
    @SerialName("due_at_epoch_day") val dueAtEpochDay: Long,
    @SerialName("updated_at_epoch_ms") val updatedAtEpochMs: Long,
    val deleted: Boolean,
)

/**
 * Mirrors `tasteProfile` (`TasteProfile.sq`, EPIC 51, #402). One row per item the
 * person likes, keyed by the derived [id] (`kind:value`) so an item recorded on
 * two devices is one row. Liked genres, formats, services, languages and company
 * are user intent, so they replicate; a disliked genre is a Muted Genre and is
 * never sent here.
 *
 * [label] rides along so another device can name the item offline, the way
 * [TriageSnoozeChange] carries its card. Soft deletes ride as [deleted] for the
 * same reason as every other table: a hard delete has no timestamp to win on.
 */
@Serializable
data class TasteProfileItemChange(
    val id: String,
    val kind: String,
    val value: String,
    val label: String,
    @SerialName("updated_at_epoch_ms") val updatedAtEpochMs: Long,
    val deleted: Boolean,
)

/**
 * Mirrors the Display Preferences group of `appSettings` (ADR 0036, #643): the ten members, stamped
 * as one by [updatedAtEpochMs]. One row per account, so the primary key is `user_id` and there is no
 * `deleted` column: the group is never removed, a person resets a value by changing it.
 *
 * Device switches are deliberately absent. Every member here is a choice the person expects on every
 * device they sign in to; `notificationsEnabled` and its neighbours describe this device (ADR 0036).
 */
@Serializable
data class DisplayPreferencesChange(
    val theme: String,
    val language: String,
    val region: String,
    @SerialName("animations_enabled") val animationsEnabled: Boolean,
    @SerialName("triage_deck_animations") val triageDeckAnimations: Boolean,
    @SerialName("tick_animations") val tickAnimations: Boolean,
    @SerialName("triage_control_scheme") val triageControlScheme: String,
    @SerialName("triage_snooze_period") val triageSnoozePeriod: String,
    @SerialName("triage_snooze_placement") val triageSnoozePlacement: String,
    @SerialName("muted_genres_in_search") val mutedGenresInSearch: Boolean,
    @SerialName("updated_at_epoch_ms") val updatedAtEpochMs: Long,
)

/**
 * Mirrors `mutedGenre` (`MutedGenre.sq`, ADR 0036, #644): the person's decision on one genre, keyed by its
 * media type and TMDB id. A live row mutes the genre whatever its default; a tombstone unmutes it. The
 * tombstone is what a plain delete would lose, so it is sent like any other row.
 */
@Serializable
data class MutedGenreChange(
    @SerialName("media_type") val mediaType: String,
    @SerialName("genre_id") val genreId: Long,
    val name: String,
    val deleted: Boolean,
    @SerialName("updated_at_epoch_ms") val updatedAtEpochMs: Long,
)

/**
 * Mirrors `mutedGenreChoice` (`MutedGenreChoice.sq`, ADR 0036, #644): the marker that the person has chosen
 * their muted set, with the defaults in force at that choice. One row per account, and no `deleted`: the
 * marker is never removed, only written again.
 */
@Serializable
data class MutedGenreChoiceChange(
    @SerialName("defaults_at_choice") val defaultsAtChoice: String,
    @SerialName("updated_at_epoch_ms") val updatedAtEpochMs: Long,
)
