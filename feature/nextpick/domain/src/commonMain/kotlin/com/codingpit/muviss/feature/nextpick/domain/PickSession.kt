package com.codingpit.muviss.feature.nextpick.domain

import com.codingpit.muviss.feature.nextpick.api.PickCriteria
import com.codingpit.muviss.feature.nextpick.api.PickSource
import com.codingpit.muviss.feature.nextpick.api.SessionLength
import com.codingpit.muviss.models.MediaId
import com.codingpit.muviss.models.MediaType

/**
 * What the session needs to know about the person and the moment to decide what is worth asking.
 * Everything here is read once when the session opens; nothing in it is stored back.
 */
data class PickContext(
    val length: SessionLength = SessionLength.DEFAULT,
    /** False offline: only the library can answer, so the session says so and asks nothing about the catalogue. */
    val online: Boolean = true,
    /** Whether the library has anything unstarted to offer. Without it "my list" has no answer. */
    val hasBacklog: Boolean = true,
    /** Whether anything in the library has been watched, which is what "a rewatch is fine" needs. */
    val hasWatchedTitles: Boolean = false,
    /** The title that was just finished, when the session follows a Completion: what "more like this" is about. */
    val anchorCandidate: MediaId? = null,
    /** Whether the person's streaming services are known. If not, "only my services" has no meaning and is not offered. */
    val servicesKnown: Boolean = false,
    /** The questions a filled Taste Profile (#402) already answers, so the session does not ask them again. */
    val answeredByProfile: Set<PickQuestion> = emptySet(),
    /** The criteria that profile contributes before the first question. */
    val startingCriteria: PickCriteria = PickCriteria(),
)

/**
 * A Pick Session as a value (EPIC 51, ADR 0032): the adaptive run of questions that ends in a
 * [PickCriteria]. Pure and deterministic: the same context and the same answers always give the same
 * questions in the same order, which is what makes the flow testable without a screen.
 *
 * Every question is skippable and a skipped one adds no constraint. A skip still counts against the
 * length, since the person was shown it. A question is left out entirely when its answer could not
 * change the result: offline, with an empty backlog, once "my list" makes the catalogue irrelevant, or
 * when the profile already answers it. Answers live in this object only; nothing is stored.
 */
class PickSession private constructor(
    private val context: PickContext,
    val criteria: PickCriteria,
    private val shown: Int,
    private val settled: Set<PickQuestion>,
) {

    /** The question to show now, or null when the session is over and [criteria] is final. */
    val question: PickQuestion? get() = if (shown >= context.length.maxQuestions) null else nextEligible()

    val isComplete: Boolean get() = question == null

    /** Whether "only my streaming services" is worth offering inside [PickQuestion.ERA_AND_SERVICES]. */
    val offersServices: Boolean get() = context.servicesKnown

    /** How many questions have been shown so far (answered or skipped). */
    val asked: Int get() = shown

    /**
     * Records [answer] to the current question. A finished session returns itself: an answer that lands after the
     * last question (a double tap, a late event) changes nothing and must not throw (#1164). An answer to a question
     * that is not the current one is a programming error, and the caller is expected to drop it before it gets here.
     */
    fun answer(answer: PickAnswer): PickSession {
        val current = question ?: return this
        require(answer.question == current) { "asked $current, got ${answer.question}" }
        return advance(answer.applyTo(criteria), current)
    }

    /** Skips the current question: no constraint, one slot spent. A finished session returns itself (#1164). */
    fun skip(): PickSession = advance(criteria, question ?: return this)

    private fun advance(next: PickCriteria, done: PickQuestion) = PickSession(context, next, shown + 1, settled + done)

    private fun nextEligible(): PickQuestion? = askOrder().firstOrNull { it !in settled && it !in context.answeredByProfile && isWorthAsking(it) }

    /**
     * The catalogue order, except that a session opened from a Completion asks [PickQuestion.ANCHOR] first.
     * Otherwise a Quick session (two questions) never reaches it, and the title just finished would be the
     * one thing the person was never asked about (#548).
     */
    private fun askOrder(): List<PickQuestion> {
        val catalogue = if (context.servicesKnown) servicesBeforeMood else PickQuestion.entries
        return if (context.anchorCandidate == null) catalogue else listOf(PickQuestion.ANCHOR) + catalogue.filter { it != PickQuestion.ANCHOR }
    }

    private fun isWorthAsking(question: PickQuestion): Boolean = when (question) {
        PickQuestion.SOURCE -> context.online && context.hasBacklog

        PickQuestion.FORMAT_AND_TIME, PickQuestion.MOOD, PickQuestion.COMPANY -> true

        PickQuestion.ANCHOR -> context.online && context.anchorCandidate != null && criteria.source != PickSource.MY_LIST

        // Asked for a library-only pick too: era ranks the library, and "only my services" filters it by its cache (#815).
        PickQuestion.ERA_AND_SERVICES -> context.online

        PickQuestion.COMMITMENT -> criteria.type != MediaType.MOVIE

        PickQuestion.REWATCH -> context.hasWatchedTitles && criteria.source != PickSource.SOMETHING_NEW
    }

    companion object {
        /**
         * The catalogue order with [PickQuestion.ERA_AND_SERVICES] moved ahead of [PickQuestion.MOOD], used when the
         * person's services are known. A Standard session has four slots: an anchored one spent them on ANCHOR, SOURCE,
         * FORMAT and MOOD, so the services question was never reached (#815). At Standard length mood is the question
         * that gives way, because the Completion already says what the person liked. This is the owner's decision
         * (#928, 2026-12-04): Standard stays four questions, the services question is not dropped, and the
         * anchored session's mood question is what falls out. Pinned by `anchored_standard_with_services_known_drops_mood...`.
         */
        private val servicesBeforeMood: List<PickQuestion> = PickQuestion.entries.flatMap { question ->
            when (question) {
                PickQuestion.MOOD -> listOf(PickQuestion.ERA_AND_SERVICES, PickQuestion.MOOD)
                PickQuestion.ERA_AND_SERVICES -> emptyList()
                else -> listOf(question)
            }
        }

        /**
         * Opens a session. The source is decided up front when no question can: offline there is only the
         * library, and with an empty library there is only the catalogue.
         */
        fun start(context: PickContext): PickSession {
            // The sets may be the caller's mutable ones; the session must not change under its reader.
            val owned = context.copy(
                answeredByProfile = context.answeredByProfile.toSet(),
                startingCriteria = context.startingCriteria.copy(moods = context.startingCriteria.moods.toSet()),
            )
            var criteria = owned.startingCriteria
            if (!context.online) {
                criteria = criteria.copy(source = PickSource.MY_LIST)
            } else if (!context.hasBacklog) {
                criteria = criteria.copy(source = PickSource.SOMETHING_NEW)
            }
            return PickSession(owned, criteria, shown = 0, settled = emptySet())
        }
    }
}
