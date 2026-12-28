package com.codingpit.muviss.core.database

import kotlin.math.abs

/**
 * The two rules every writer of `episodePlay` shares (#1709, ADR 0013's second amendment): which of two versions of
 * one viewing outranks the other whatever their stamps ([dominates]), and which viewings a removal by the person takes
 * with it ([inferredRemovals]). A pull (`RemoteApplier`) and a restore (`SqlDelightBackupRestorer`) both call these;
 * the server's `discard_stale_episode_play_write()` is the same rule in SQL, and `FakeSupabaseServer` models that SQL
 * on its own, so the fake still tests the server rather than this file.
 */
data class PlayState(val deleted: Boolean, val merged: Boolean, val rewatch: Boolean, val removedAtEpochMs: Long?) {

    /**
     * Whether this version wins over [other] on precedence alone, before any stamp is compared. A removal by the person
     * (`deleted`, not `merged`) beats anything the merge wrote. An inferred removal (`deleted`, `merged`, with the
     * removal's time) beats an unmarked merge write the same way, as long as neither carries the mark: a marked copy is
     * a rewatch the person recorded, which they never removed. Neither side dominating falls through to the stamps.
     */
    fun dominates(other: PlayState): Boolean = deleted && other.merged && (!merged || (removedAtEpochMs != null && !rewatch && !other.rewatch))

    companion object {
        /**
         * Which of one episode's unmarked, not yet removed [candidates] the person removed along with one of their
         * [removals], each with that removal's time: a candidate recorded within [windowMs] of a removed viewing, and
         * no later than it was removed. A viewing recorded after the removal is a new one, such as ticking an episode
         * again a minute after un-ticking it.
         *
         * Pairwise, and only against removals by the person, never against what this inferred before: both inputs of
         * a pair are fixed (the viewing time is in the id, and a removal by the person is final), so a viewing that
         * arrives later can never change an earlier answer, and every arrival order reaches the same one.
         *
         * A removed viewing that carries the mark takes nothing with it (#1709 r7). A rewatch repeats an earlier
         * viewing, which is usually within the window: before it, or after it when its clock was slow. Seen from the
         * rewatch alone, that original and a duplicate of the rewatch look the same, so no pairwise rule can tell them
         * apart, and removing the rewatch must not remove the original. An unmarked duplicate of the rewatch is left
         * to the merge, which folds it into the original when it is within the window of it, and otherwise keeps it:
         * one viewing too many, which the person can remove, rather than one lost.
         */
        fun inferredRemovals(candidates: List<PlayFacts>, removals: List<PlayFacts>, windowMs: Long): Map<String, Long> {
            val unmarkedRemovals = removals.filterNot { it.rewatch }
            if (unmarkedRemovals.isEmpty()) return emptyMap()
            return candidates.filterNot { it.rewatch }.mapNotNull { play ->
                unmarkedRemovals
                    .filter { abs(play.watchedAtEpochMs - it.watchedAtEpochMs) <= windowMs && play.watchedAtEpochMs <= it.removalTime }
                    .minOfOrNull { it.removalTime }
                    ?.let { play.id to it }
            }.toMap()
        }
    }
}

/** What [PlayState.inferredRemovals] reads of a row. [removalTime] is when the person removed it, not its stamp. */
data class PlayFacts(val id: String, val watchedAtEpochMs: Long, val rewatch: Boolean, val removalTime: Long)

val EpisodePlay.playState: PlayState get() = PlayState(deleted, merged, rewatch, removedAtEpochMs)

/** A removal's time: `removedAtEpochMs`, which every removal by the person writes, else the stamp (a removal written before it). */
val EpisodePlay.playFacts: PlayFacts get() = PlayFacts(id, watchedAtEpochMs, rewatch, removedAtEpochMs ?: updatedAtEpochMs)
