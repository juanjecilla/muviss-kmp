package com.codingpit.muviss.feature.nextpick.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.codingpit.muviss.core.common.crash.launchInReporting
import com.codingpit.muviss.core.common.crash.launchReporting
import com.codingpit.muviss.feature.nextpick.api.NextPickPreferences
import com.codingpit.muviss.feature.nextpick.domain.NextPickActions
import com.codingpit.muviss.feature.nextpick.domain.NextPickResultMode
import com.codingpit.muviss.feature.nextpick.domain.PickAnswer
import com.codingpit.muviss.feature.nextpick.domain.PickContext
import com.codingpit.muviss.feature.nextpick.domain.PickEngine
import com.codingpit.muviss.feature.nextpick.domain.PickQuestion
import com.codingpit.muviss.feature.nextpick.domain.PickResult
import com.codingpit.muviss.feature.nextpick.domain.PickSession
import com.codingpit.muviss.feature.nextpick.domain.RankedPick
import com.codingpit.muviss.feature.nextpick.domain.presentation
import com.codingpit.muviss.models.MediaId
import com.codingpit.muviss.models.MediaSummary
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.update

/** What the screen shows. A pick is never a status: the three outcomes only say what the person did with it. */
sealed interface PickSessionUiState {
    data object Loading : PickSessionUiState

    /** One question at a time. [step] is 1-based, out of [total]. */
    data class Asking(
        val question: PickQuestion,
        val step: Int,
        val total: Int,
        val offline: Boolean,
        val canGoBack: Boolean,
        /** The title the session is about when it was opened from a Completion; "more like it" is about this one (#548). */
        val anchor: MediaId? = null,
        /** Whether the person's services are known, so the question offers "only my services" (#815). */
        val offersServices: Boolean = false,
    ) : PickSessionUiState

    /**
     * The picks on screen, in rank order, drawn as [mode] says. Each row has its own [outcomes] entry once the
     * person has added, refused or snoozed it, and is in [failed] when the last of those writes failed; its
     * actions stay available to try again.
     */
    data class Result(
        val mode: NextPickResultMode,
        val picks: List<RankedPick>,
        val offline: Boolean,
        val outcomes: Map<MediaId, PickOutcome> = emptyMap(),
        val failed: Set<MediaId> = emptySet(),
    ) : PickSessionUiState

    /**
     * The rules found nothing that fits; the screen says so and offers to start again. [onlyMyServices] is set when the
     * answers included "only my services", so the screen can say what an empty result means under that flag (#762).
     */
    data class NoPick(val onlyMyServices: Boolean = false) : PickSessionUiState

    data object Failed : PickSessionUiState
}

enum class PickOutcome { ADDED, NOT_FOR_ME, SNOOZED }

/**
 * Drives one Pick Session (EPIC 51, #400, #401): the domain [PickSession] asks, the [PickEngine] picks, and the
 * result is handed to whichever presentation the mode names. Answers and picks live here only; nothing is
 * written except through [NextPickActions], which are the existing Add, Skip and Snooze writes.
 *
 * The mode is read once per session, in [start], so a change in Settings applies to the next session and never
 * reshuffles one that is on screen.
 *
 * [context] is read by the caller once per session, so the ViewModel stays free of platform types.
 */
class PickSessionViewModel(
    private val context: suspend () -> PickContext,
    private val engine: PickEngine,
    private val actions: NextPickActions,
    private val preferences: NextPickPreferences,
    /** The title a Completion just finished, when the session was opened from one (#548). Null otherwise. */
    private val anchor: MediaId? = null,
) : ViewModel() {

    private val _state = MutableStateFlow<PickSessionUiState>(PickSessionUiState.Loading)
    val state: StateFlow<PickSessionUiState> = _state.asStateFlow()

    private var readContext: PickContext? = null
    private var session: PickSession? = null

    /**
     * The gather in flight, if any: the pick for the question just answered, the "another" pick, or a fresh session's
     * first pick. A new gather cancels the one before it, so two never run together (#1143), and "another" is ignored
     * while one is running.
     */
    private var gather: Job? = null

    /**
     * Bumped whenever the screen moves on from the session it shows: an answer or a skip, back, and a fresh
     * [start] (before its reads, which suspend, and again once they land). A pick started under an older value
     * must not write its result, or pool, or it would overwrite the screen the person moved to.
     */
    private var generation = 0
    private val previous = ArrayDeque<PickSession>()
    private var mode: NextPickResultMode = NextPickResultMode.ONE_PICK

    /** Every title already drawn this session, so "another" and a refill never repeat one. */
    private val shown = mutableSetOf<MediaId>()

    /** Titles with a write in flight, kept across "another" and "Start again" so none is written twice. */
    private val writing = mutableSetOf<MediaId>()

    /**
     * The engine's ranked pool for the current answers, read once. "Another" takes the next pick from it, so
     * it costs no new TMDB requests (#548). Dropped whenever the answers or the criteria change.
     */
    private var pool: PickResult? = null
    private var poolLimit = 0

    /** Titles ruled on in Triage, including in the Deck this session handed its picks to (#1892). */
    private var decided: Set<MediaId> = emptySet()

    init {
        start()
        actions.observeDecided()
            .onEach { onDecided(it) }
            .launchInReporting(viewModelScope)
    }

    /**
     * The Deck takes the picks away and "Back to Next Pick" returns to this same session, so a title decided there
     * would be listed again with "Add" (#1892). It is dropped from the result; a title decided *here* keeps its
     * outcome, since the person just saw it. When nothing is left, the pool is asked for the next unseen picks.
     */
    private fun onDecided(ids: Set<MediaId>) {
        decided = ids
        val result = _state.value as? PickSessionUiState.Result ?: return
        val kept = result.picks.filter { keeps(it, result) }
        if (kept.size == result.picks.size) return
        if (kept.isNotEmpty()) {
            _state.value = result.copy(picks = kept)
        } else {
            launchGather { pickNext() }
        }
    }

    private fun keeps(pick: RankedPick, result: PickSessionUiState.Result): Boolean {
        val id = pick.candidate.id
        return id !in decided || id in result.outcomes || id in result.failed || id in writing
    }

    /** Starts a fresh session, reading the context and the result mode again. Used on open and by "Start again". */
    fun start() {
        launchGather {
            // Bumped before the reads, which suspend: a pick still in flight from the old session must not land over
            // Loading, or over Failed when a read fails. The bump after the reads catches picks started during them.
            generation++
            _state.value = PickSessionUiState.Loading
            // The result mode is read here too, so a failed database read ends in Failed, not a spinner.
            val (opened, chosen) = try {
                context().withAnchor() to preferences.resultMode.first().presentation()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (@Suppress("TooGenericExceptionCaught") failure: Exception) { // As in pickNext: Failed offers Retry, and the reporter still gets it.
                _state.value = PickSessionUiState.Failed
                throw failure
            }
            readContext = opened
            mode = chosen
            session = PickSession.start(opened)
            generation++
            previous.clear()
            shown.clear()
            pool = null
            advance()
        }
    }

    /** An answer to a question the session has already moved past is a late event and is ignored (a double tap). */
    fun answer(answer: PickAnswer) = step(expecting = answer.question) { it.answer(answer) }

    fun skipQuestion() = step { it.skip() }

    /** Goes back one question. Returns false when there is none, so the screen can leave instead. */
    fun back(): Boolean {
        val last = previous.removeLastOrNull() ?: return false
        session = last
        generation++
        pool = null
        launchGather { advance() }
        return true
    }

    /**
     * The "another" button: the next picks for the same answers, never one already drawn. The count drawn is the
     * mode's [NextPickResultMode.pickCount], so One Pick steps to the next single title.
     */
    fun another() {
        // Only once every question is answered: a back into an open question must not draw over it. A gather already
        // in flight answers this tap (#1143), so a double tap starts one gather, not two.
        val live = session ?: return
        if (live.question != null || gather?.isActive == true) return
        launchGather { pickNext() }
    }

    fun add(id: MediaId) = act(id, PickOutcome.ADDED) { actions.add(it.candidate.summary) }

    fun notForMe(id: MediaId) = act(id, PickOutcome.NOT_FOR_ME) { actions.notForMe(it.candidate.summary) }

    fun snooze(id: MediaId) = act(id, PickOutcome.SNOOZED) { actions.snooze(it.candidate.summary) }

    /**
     * The titles the Deck may take (#554): the picks the library does not hold and the person has not acted on. Triage's
     * undo removes a collection entry and its ticks, and Triage excludes what is already in the library, so a backlog
     * title could not be swiped there. A pick with an outcome, a write in flight, or a failed write is left out: the
     * person has already ruled on it here, and it must not come back as a card.
     */
    fun deckSeeds(): List<MediaSummary> {
        val result = _state.value as? PickSessionUiState.Result ?: return emptyList()
        val acted = result.outcomes.keys + result.failed + writing
        return result.picks
            .filter { it.candidate.libraryStatus == null && it.candidate.id !in acted }
            .map { it.candidate.summary }
    }

    /**
     * Applies one answer or skip to the open question. A finished session has no question left, and a late tap for a
     * question already answered matches nothing: both are ignored, so the session never sees an event it cannot take.
     */
    private fun step(expecting: PickQuestion? = null, next: (PickSession) -> PickSession) {
        val now = session?.takeIf { it.question != null && (expecting == null || it.question == expecting) } ?: return
        previous.addLast(now)
        session = next(now)
        generation++
        pool = null
        launchGather { advance() }
    }

    /** Runs [block] as the one gather, cancelling the gather it replaces. Reporting goes through [launchReporting]. */
    private fun launchGather(block: suspend () -> Unit) {
        gather?.cancel()
        gather = viewModelScope.launchReporting { block() }
    }

    private suspend fun advance() {
        val live = session ?: return
        val read = readContext ?: return
        val question = live.question
        if (question != null) {
            _state.value = PickSessionUiState.Asking(
                question = question,
                step = live.asked + 1,
                total = read.length.maxQuestions,
                offline = !read.online,
                canGoBack = previous.isNotEmpty(),
                anchor = read.anchorCandidate,
                offersServices = read.servicesKnown,
            )
        } else {
            pickNext()
        }
    }

    private suspend fun pickNext() {
        val live = session ?: return
        val read = readContext ?: return
        val count = mode.pickCount
        val started = generation
        try {
            // A pool that still holds enough unseen picks, or that already held everything the engine had, is reused.
            val cached = pool?.takeIf { held -> held.picks.count { it.candidate.id !in shown } >= count || held.picks.size < poolLimit }
            val limit = if (cached == null) maxOf(POOL_SIZE, shown.size + count) else poolLimit
            val result = cached ?: engine.pick(live.criteria, read, limit = limit)
            // The person moved on while this pick was in flight (back, or a new session): its result is not theirs to
            // show, and it must not become the pool either, or a later "another" would draw from the old answers.
            if (started != generation) return
            if (cached == null) {
                pool = result
                poolLimit = limit
            }
            val next = result.picks.filter { it.candidate.id !in shown && it.candidate.id !in decided }.take(count)
            if (next.isEmpty()) {
                _state.value = PickSessionUiState.NoPick(onlyMyServices = live.criteria.onlyMyServices)
            } else {
                shown += next.map { it.candidate.id }
                _state.value = PickSessionUiState.Result(mode, next, result.offline)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (@Suppress("TooGenericExceptionCaught") failure: Exception) { // Any failure ends the session visibly; rethrown so the crash reporter sees it (it drops a Routine Failure, MUVISS-B).
            if (started == generation) _state.value = PickSessionUiState.Failed
            throw failure
        }
    }

    /** The context the session runs on: the caller's, with the anchor it was opened from (#548). */
    private fun PickContext.withAnchor(): PickContext = anchor?.let { copy(anchorCandidate = it) } ?: this

    /**
     * One write per title: a second tap, or another action, on a title whose write is in flight or landed is
     * ignored. Pending titles are tracked by id, so a write still in flight for an older pick does not block
     * the ones shown now, and "Start again" cannot write a title a second time while its first write is
     * pending. The outcome is applied only while the screen still shows that title, so a write that ends after
     * "another" cannot bring the old pick back.
     */
    private fun act(id: MediaId, outcome: PickOutcome, write: suspend (RankedPick) -> Unit) {
        val result = _state.value as? PickSessionUiState.Result ?: return
        val pick = result.picks.firstOrNull { it.candidate.id == id } ?: return
        if (id in writing || id in result.outcomes) return
        writing += id
        viewModelScope.launchReporting {
            try {
                write(pick)
                updateResultShowing(id) { it.copy(outcomes = it.outcomes + (id to outcome), failed = it.failed - id) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (@Suppress("TooGenericExceptionCaught") failure: Exception) { // Shown, then rethrown for the crash reporter.
                updateResultShowing(id) { it.copy(failed = it.failed + id) }
                throw failure
            } finally {
                writing -= id
            }
        }
    }

    private fun updateResultShowing(id: MediaId, change: (PickSessionUiState.Result) -> PickSessionUiState.Result) {
        _state.update { now ->
            if (now is PickSessionUiState.Result && now.picks.any { it.candidate.id == id }) change(now) else now
        }
    }
}

/**
 * How many ranked picks one gather keeps for "Another". The engine's [PickEngine.DEFAULT_LIMIT] is what one pick
 * shows; this is how far "Another" can go before the answers have to change. The TMDB cost is the same at any limit.
 */
private const val POOL_SIZE = 20
