@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.codingpit.muviss.feature.nextpick.ui

import com.codingpit.muviss.feature.nextpick.api.NextPickPreferences
import com.codingpit.muviss.feature.nextpick.api.PickSource
import com.codingpit.muviss.feature.nextpick.api.ResultMode
import com.codingpit.muviss.feature.nextpick.api.SessionLength
import com.codingpit.muviss.feature.nextpick.domain.CandidateSource
import com.codingpit.muviss.feature.nextpick.domain.NextPickResultMode
import com.codingpit.muviss.feature.nextpick.domain.PickAnswer
import com.codingpit.muviss.feature.nextpick.domain.PickCandidate
import com.codingpit.muviss.feature.nextpick.domain.PickCandidates
import com.codingpit.muviss.feature.nextpick.domain.PickContext
import com.codingpit.muviss.feature.nextpick.domain.PickEngine
import com.codingpit.muviss.feature.nextpick.domain.PickExclusions
import com.codingpit.muviss.feature.nextpick.domain.PickHistory
import com.codingpit.muviss.feature.nextpick.domain.PickHistoryReader
import com.codingpit.muviss.feature.nextpick.domain.PickMuting
import com.codingpit.muviss.feature.nextpick.domain.PickQuestion
import com.codingpit.muviss.models.MediaId
import com.codingpit.muviss.models.MutedGenres
import com.codingpit.muviss.models.WatchStatus
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class PickSessionViewModelTest {

    /** An engine whose pick waits on [gate], so a test can act while a pick is in flight. */
    private fun gatedViewModel(gate: CompletableDeferred<Unit>, pool: List<PickCandidate>, context: suspend () -> PickContext) = PickSessionViewModel(
        context = context,
        engine = PickEngine(
            sources = listOf(
                PickCandidates { _, _ ->
                    gate.await()
                    pool
                },
            ),
            exclusions = PickExclusions { emptySet() },
            history = PickHistoryReader { PickHistory() },
            muting = PickMuting { MutedGenres.NONE },
        ),
        actions = RecordingNextPickActions(),
        preferences = FixedPreferences(),
    )

    @Test
    fun a_double_tap_on_the_last_answer_does_not_throw() {
        // Given a quick session whose last question is answered while the pick is still in flight
        val gate = CompletableDeferred<Unit>()
        val viewModel = gatedViewModel(gate, listOf(candidate("1")), { PickContext(length = SessionLength.QUICK, online = true, hasBacklog = true) })
        viewModel.answer(PickAnswer.Source(PickSource.EITHER))
        viewModel.skipQuestion()
        assertIs<PickSessionUiState.Asking>(viewModel.state.value)

        // When the same last tap lands a second time before the pick returns
        // Then the second tap is ignored rather than thrown from requireNotNull
        viewModel.skipQuestion()
        gate.complete(Unit)
        assertIs<PickSessionUiState.Result>(viewModel.state.value)
    }

    @Test
    fun back_during_a_pick_does_not_overwrite_the_question_the_person_returned_to() {
        // Given a quick session whose last answer is in flight, so the pick has not landed
        val gate = CompletableDeferred<Unit>()
        val viewModel = gatedViewModel(gate, listOf(candidate("1")), { PickContext(length = SessionLength.QUICK, online = true, hasBacklog = true) })
        viewModel.answer(PickAnswer.Source(PickSource.EITHER))
        val beforeLast = assertIs<PickSessionUiState.Asking>(viewModel.state.value).question
        viewModel.skipQuestion()

        // When the person goes back before the pick returns, and the pick then lands
        assertTrue(viewModel.back())
        assertIs<PickSessionUiState.Asking>(viewModel.state.value)
        gate.complete(Unit)

        // Then the screen still shows the question they went back to, not the pick of the session they left
        val asking = assertIs<PickSessionUiState.Asking>(viewModel.state.value)
        assertEquals(beforeLast, asking.question)
    }

    @Test
    fun a_pick_in_flight_when_start_again_cannot_read_its_context_does_not_overwrite_failed() {
        // Given a quick session whose last answer's pick is in flight
        val pickGate = CompletableDeferred<Unit>()
        val readGate = CompletableDeferred<Unit>()
        var reads = 0
        val quick = PickContext(length = SessionLength.QUICK, online = true, hasBacklog = true)
        val viewModel = gatedViewModel(pickGate, listOf(candidate("1")), {
            if (++reads == 1) {
                quick
            } else {
                readGate.await()
                error("context unreadable")
            }
        })
        viewModel.answer(PickAnswer.Source(PickSource.EITHER))
        viewModel.skipQuestion()

        // When "Start again" cannot read its context, and only afterwards does the abandoned pick land
        viewModel.start()
        readGate.complete(Unit)
        assertIs<PickSessionUiState.Failed>(viewModel.state.value)
        pickGate.complete(Unit)

        // Then the screen keeps Failed, so Retry stays on screen, instead of the abandoned pick's result
        assertIs<PickSessionUiState.Failed>(viewModel.state.value)
    }

    @Test
    fun a_stale_pick_that_lands_last_does_not_become_the_pool_another_draws_from() {
        // Given a pick for the last answer, then back and a different last answer: two picks in flight, one per answer
        val staleGate = CompletableDeferred<Unit>()
        val currentGate = CompletableDeferred<Unit>()
        var gathers = 0
        val viewModel = PickSessionViewModel(
            context = { PickContext(length = SessionLength.QUICK, online = true, hasBacklog = true) },
            engine = PickEngine(
                sources = listOf(
                    PickCandidates { _, _ ->
                        gathers++
                        if (gathers == 1) {
                            staleGate.await()
                            listOf(candidate("a1"), candidate("a2"))
                        } else {
                            currentGate.await()
                            listOf(candidate("b1"), candidate("b2"))
                        }
                    },
                ),
                exclusions = PickExclusions { emptySet() },
                history = PickHistoryReader { PickHistory() },
                muting = PickMuting { MutedGenres.NONE },
            ),
            actions = RecordingNextPickActions(),
            preferences = FixedPreferences(),
        )
        viewModel.answer(PickAnswer.Source(PickSource.EITHER))
        viewModel.skipQuestion()
        assertTrue(viewModel.back())
        viewModel.answer(PickAnswer.FormatAndTime(type = null, runtime = null))

        // When the current pick lands first, the stale one lands last, and "another" is pressed
        currentGate.complete(Unit)
        staleGate.complete(Unit)
        viewModel.another()

        // Then "another" draws the next title of the current answers, not one of the stale pick's titles
        val shown = assertIs<PickSessionUiState.Result>(viewModel.state.value).picks.map { it.candidate.id }
        assertEquals(listOf(MediaId.tmdbMovie("b2")), shown)
    }

    @BeforeTest
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @AfterTest
    fun tearDown() = Dispatchers.resetMain()

    private val noQuestions = PickContext(length = SessionLength.NONE, online = true, hasBacklog = true)

    private fun viewModel(
        pool: List<PickCandidate>,
        context: PickContext,
        actions: RecordingNextPickActions = RecordingNextPickActions(),
        mode: NextPickResultMode = NextPickResultMode.ONE_PICK,
    ) = PickSessionViewModel(
        context = { context },
        engine = engineOver(pool),
        actions = actions,
        preferences = FixedPreferences(mode),
    )

    private fun viewModelFromCompletion(anchor: MediaId, pool: List<com.codingpit.muviss.feature.nextpick.domain.PickCandidate> = listOf(candidate("1"))) = PickSessionViewModel(context = { PickContext(length = SessionLength.QUICK, online = true, hasBacklog = true) }, engine = engineOver(pool), actions = RecordingNextPickActions(), preferences = FixedPreferences(), anchor = anchor)

    @Test
    fun online_session_opens_on_the_first_question_out_of_the_standard_length() {
        // Given an online person with a backlog and the standard length
        val viewModel = viewModel(listOf(candidate("1")), PickContext(length = SessionLength.STANDARD, online = true, hasBacklog = true))

        // When the session opens
        val state = viewModel.state.value

        // Then the first question is asked, counted as step one of four
        val asking = assertIs<PickSessionUiState.Asking>(state)
        assertEquals(1, asking.step)
        assertEquals(4, asking.total)
        assertEquals(PickQuestion.SOURCE, asking.question)
    }

    @Test
    fun offline_session_never_asks_where_the_pick_comes_from() {
        // Given the person is offline
        val viewModel = viewModel(listOf(candidate("1")), PickContext(length = SessionLength.QUICK, online = false, hasBacklog = true))

        // When the session opens
        val asking = assertIs<PickSessionUiState.Asking>(viewModel.state.value)

        // Then the source question is skipped: only the library can answer offline
        assertTrue(asking.offline)
        assertTrue(asking.question != PickQuestion.SOURCE)
    }

    @Test
    fun answering_every_question_ends_in_a_pick_for_the_person_to_act_on() {
        // Given a quick session over a pool with one title
        val viewModel = viewModel(listOf(candidate("1", "Dune")), PickContext(length = SessionLength.QUICK, online = true, hasBacklog = true))

        // When the person answers the source question and skips the next
        viewModel.answer(PickAnswer.Source(PickSource.EITHER))
        viewModel.skipQuestion()

        // Then the session ends in the one title the pool had, with no outcome yet
        val result = assertIs<PickSessionUiState.Result>(viewModel.state.value)
        assertEquals("Dune", result.picks.single().candidate.summary.title)
        assertTrue(result.outcomes.isEmpty())
    }

    @Test
    fun an_empty_pool_says_nothing_fits_rather_than_inventing_a_pick() {
        // Given a session over nothing at all
        val viewModel = viewModel(emptyList(), noQuestions)

        // When the session has no questions and no candidates
        // Then it says nothing fits
        assertIs<PickSessionUiState.NoPick>(viewModel.state.value)
    }

    @Test
    fun add_records_the_outcome_for_that_title_and_calls_the_add_action_once() {
        // Given a session that ended in a pick
        val actions = RecordingNextPickActions()
        val viewModel = viewModel(listOf(candidate("7")), noQuestions, actions)

        // When the person adds it
        viewModel.add(MediaId.tmdbMovie("7"))

        // Then the Add action ran for that title and the screen knows the outcome for it
        assertEquals(listOf(MediaId.tmdbMovie("7")), actions.added)
        assertEquals(PickOutcome.ADDED, assertIs<PickSessionUiState.Result>(viewModel.state.value).outcomes[MediaId.tmdbMovie("7")])
    }

    @Test
    fun a_second_tap_on_an_acted_row_does_nothing() {
        // Given a title already refused
        val actions = RecordingNextPickActions()
        val viewModel = viewModel(listOf(candidate("7")), noQuestions, actions)
        viewModel.notForMe(MediaId.tmdbMovie("7"))

        // When the same row is tapped again
        viewModel.add(MediaId.tmdbMovie("7"))

        // Then no second write happens
        assertEquals(listOf(MediaId.tmdbMovie("7")), actions.refused)
        assertTrue(actions.added.isEmpty())
    }

    @Test
    fun back_steps_to_the_previous_question_and_reports_false_on_the_first() {
        // Given a session that has moved past its first question
        val viewModel = viewModel(listOf(candidate("1")), PickContext(length = SessionLength.STANDARD, online = true, hasBacklog = true))
        viewModel.answer(PickAnswer.Source(PickSource.MY_LIST))

        // When the person goes back
        val wentBack = viewModel.back()

        // Then the earlier question is shown again, and back on the first question says so
        assertTrue(wentBack)
        assertEquals(PickQuestion.SOURCE, assertIs<PickSessionUiState.Asking>(viewModel.state.value).question)
        assertEquals(false, viewModel.back())
    }

    @Test
    fun top_picks_draws_five_titles_in_the_engines_order() {
        // Given a pool of seven titles
        val pool = (1..7).map { candidate("$it") }

        // When the session ends in Top Picks
        val result = assertIs<PickSessionUiState.Result>(viewModel(pool, noQuestions, mode = NextPickResultMode.TOP_PICKS).state.value)

        // Then five distinct titles are drawn, and they are the top of the same list One Pick starts from
        assertEquals(NextPickResultMode.TOP_PICKS, result.mode)
        assertEquals(5, result.picks.size)
        assertEquals(5, result.picks.map { it.candidate.id }.toSet().size)
        val onePick = assertIs<PickSessionUiState.Result>(viewModel(pool, noQuestions).state.value)
        assertEquals(onePick.picks.single(), result.picks.first())
    }

    @Test
    fun another_in_one_pick_steps_to_a_title_never_drawn_before() {
        // Given a one-pick session over three titles
        val pool = (1..3).map { candidate("$it") }
        val viewModel = viewModel(pool, noQuestions)
        val first = assertIs<PickSessionUiState.Result>(viewModel.state.value).picks.single().candidate.id

        // When the person asks for another, twice
        viewModel.another()
        val second = assertIs<PickSessionUiState.Result>(viewModel.state.value).picks.single().candidate.id
        viewModel.another()
        val third = assertIs<PickSessionUiState.Result>(viewModel.state.value).picks.single().candidate.id

        // Then each one is new
        assertEquals(3, setOf(first, second, third).size)
    }

    @Test
    fun a_refused_row_in_top_picks_leaves_the_other_rows_actionable() {
        // Given five picks on screen
        val actions = RecordingNextPickActions()
        val viewModel = viewModel((1..5).map { candidate("$it") }, noQuestions, actions, NextPickResultMode.TOP_PICKS)
        val refused = assertIs<PickSessionUiState.Result>(viewModel.state.value).picks.first().candidate.id

        // When the first row is refused
        viewModel.notForMe(refused)

        // Then only that row carries an outcome, and only it was written
        val result = assertIs<PickSessionUiState.Result>(viewModel.state.value)
        assertEquals(mapOf(refused to PickOutcome.NOT_FOR_ME), result.outcomes)
        assertEquals(listOf(refused), actions.refused)
    }

    @Test
    fun deck_seeds_are_only_the_picks_the_library_does_not_hold() {
        // Given a pool with one title already in the library and one not
        val inLibrary = candidate("1", "In library").copy(libraryStatus = WatchStatus.NOT_STARTED, source = CandidateSource.BACKLOG)
        val fresh = candidate("2", "Fresh")
        val viewModel = viewModel(listOf(inLibrary, fresh), noQuestions, mode = NextPickResultMode.DECK)

        // When the person opens the Deck
        val seeds = viewModel.deckSeeds()

        // Then only the title the library does not hold is handed to Triage, because Triage excludes the library
        assertEquals(listOf(MediaId.tmdbMovie("2")), seeds.map { it.id })
        assertNotEquals(inLibrary.id, seeds.single().id)
    }

    @Test
    fun a_pick_the_person_already_acted_on_here_is_not_handed_to_the_deck() {
        // Given three picks, all in the catalogue (so none is in the library yet), and two of them acted on
        val added = candidate("1", "Added here")
        val refused = candidate("2", "Refused here")
        val untouched = candidate("3", "Untouched")
        val viewModel = viewModel(listOf(added, refused, untouched), noQuestions, mode = NextPickResultMode.DECK)

        viewModel.add(added.id)
        viewModel.notForMe(refused.id)

        // When the person opens the Deck, only the pick they have not acted on becomes a card: an acted-on title
        // would come back in Triage, where an undo could remove what the Add just saved
        assertEquals(listOf(untouched.id), viewModel.deckSeeds().map { it.id })
    }

    @Test
    fun a_title_decided_in_the_deck_is_no_longer_listed_when_the_person_comes_back() {
        // Given a Deck result, with more titles waiting in the pool
        val actions = RecordingNextPickActions()
        val pool = (1..8).map { candidate("$it", "Title $it") }
        val viewModel = viewModel(pool, noQuestions, actions, mode = NextPickResultMode.DECK)
        val before = assertIs<PickSessionUiState.Result>(viewModel.state.value).picks.map { it.candidate.id }
        assertTrue(before.size >= 2)

        // When the person decides on two of them in the Deck (Triage reports them as decided)
        actions.decided.value = before.take(2).toSet()

        // Then the result no longer lists them, and nothing is listed twice
        val after = assertIs<PickSessionUiState.Result>(viewModel.state.value).picks.map { it.candidate.id }
        assertTrue(after.none { it in before.take(2) })
        assertEquals(before.size - 2, after.size)
    }

    @Test
    fun a_title_refused_here_keeps_its_outcome_after_triage_reports_it_decided() {
        // Not for me writes a Skip, which Triage reports as decided; the row must stay with its outcome, not vanish
        val actions = RecordingNextPickActions()
        val refused = candidate("1", "Refused here")
        val viewModel = viewModel(listOf(refused, candidate("2")), noQuestions, actions, mode = NextPickResultMode.DECK)

        viewModel.notForMe(refused.id)
        actions.decided.value = setOf(refused.id)

        val result = assertIs<PickSessionUiState.Result>(viewModel.state.value)
        assertEquals(PickOutcome.NOT_FOR_ME, result.outcomes[refused.id])
        assertTrue(result.picks.any { it.candidate.id == refused.id })
    }

    @Test
    fun when_every_title_was_decided_in_the_deck_the_session_says_nothing_is_left() {
        val actions = RecordingNextPickActions()
        val pool = (1..3).map { candidate("$it") }
        val viewModel = viewModel(pool, noQuestions, actions, mode = NextPickResultMode.DECK)

        actions.decided.value = pool.map { it.id }.toSet()

        assertIs<PickSessionUiState.NoPick>(viewModel.state.value)
    }

    @Test
    fun a_pick_whose_write_failed_is_not_handed_to_the_deck() {
        // Given a pick whose Add failed, so the person has ruled on it here and it must not come back as a card
        val actions = RecordingNextPickActions().apply { fail = true }
        val failed = candidate("1", "Failed here")
        val viewModel = viewModel(listOf(failed, candidate("2")), noQuestions, actions, mode = NextPickResultMode.DECK)

        viewModel.add(failed.id)

        assertEquals(listOf(MediaId.tmdbMovie("2")), viewModel.deckSeeds().map { it.id })
    }

    @Test
    fun a_second_tap_while_the_add_is_in_flight_writes_once() {
        // Given a pick whose Add is still being written
        val actions = RecordingNextPickActions().apply { hold = CompletableDeferred() }
        val viewModel = viewModel(listOf(candidate("7")), noQuestions, actions)
        val id = viewModel.onePick().candidate.id
        viewModel.add(id)

        // When the person taps Add again, and then Not for me, before the write lands
        viewModel.add(id)
        viewModel.notForMe(id)
        actions.hold?.complete(Unit)

        // Then only the first action was written
        assertEquals(listOf(MediaId.tmdbMovie("7")), actions.added)
        assertEquals(emptyList(), actions.refused)
        assertEquals(PickOutcome.ADDED, assertIs<PickSessionUiState.Result>(viewModel.state.value).outcomes[id])
    }

    @Test
    fun a_write_that_lands_after_another_does_not_bring_the_old_pick_back() {
        // Given an Add still in flight on the first of two picks
        val actions = RecordingNextPickActions().apply { hold = CompletableDeferred() }
        val viewModel = viewModel(listOf(candidate("1", "First"), candidate("2", "Second")), noQuestions, actions)
        val first = viewModel.onePick().candidate.id
        viewModel.add(first)

        // When the person asks for another, and only then does the write land
        viewModel.another()
        actions.hold?.complete(Unit)

        // Then the screen keeps the new pick, with no outcome yet
        val shown = assertIs<PickSessionUiState.Result>(viewModel.state.value)
        assertNotEquals(first, shown.picks.first().candidate.id)
        assertEquals(emptyMap(), shown.outcomes)
    }

    @Test
    fun a_write_in_flight_on_an_older_pick_does_not_block_the_new_one() {
        // Given an Add still in flight on the first of two picks, and the person moved on to the second
        val actions = RecordingNextPickActions().apply { hold = CompletableDeferred() }
        val viewModel = viewModel(listOf(candidate("1", "First"), candidate("2", "Second")), noQuestions, actions)
        val first = viewModel.onePick().candidate.id
        viewModel.add(first)
        viewModel.another()
        val second = viewModel.onePick().candidate.id

        // When they tap Not for me on the second before the first write lands
        viewModel.notForMe(second)
        actions.hold?.complete(Unit)

        // Then both writes happened, and the second pick shows its own outcome
        assertEquals(listOf(first), actions.added)
        assertEquals(listOf(second), actions.refused)
        assertEquals(PickOutcome.NOT_FOR_ME, assertIs<PickSessionUiState.Result>(viewModel.state.value).outcomes[second])
    }

    @Test
    fun start_again_cannot_write_a_title_whose_first_write_is_still_in_flight() {
        // Given Adds still in flight on both picks, and the person started again
        val actions = RecordingNextPickActions().apply { hold = CompletableDeferred() }
        val viewModel = viewModel(listOf(candidate("1", "First"), candidate("2", "Second")), noQuestions, actions)
        val first = viewModel.onePick().candidate.id
        viewModel.add(first)
        viewModel.another()
        viewModel.add(viewModel.onePick().candidate.id)
        viewModel.start()
        assertEquals(first, viewModel.onePick().candidate.id)

        // When they tap Add on the first title again before its write lands
        viewModel.add(first)
        actions.hold?.complete(Unit)

        // Then each title was written once
        assertEquals(2, actions.added.size)
        assertEquals(actions.added.toSet().size, actions.added.size)
    }

    @Test
    fun a_failed_write_says_so_and_can_be_tried_again() {
        // Given writes that fail
        val actions = RecordingNextPickActions().apply { fail = true }
        val viewModel = viewModel(listOf(candidate("7")), noQuestions, actions)
        val id = viewModel.onePick().candidate.id

        // When the person adds the pick
        viewModel.add(id)

        // Then that row says it failed and has no outcome, so its actions are still there
        val failed = assertIs<PickSessionUiState.Result>(viewModel.state.value)
        assertTrue(id in failed.failed)
        assertEquals(null, failed.outcomes[id])

        // And a second try, once writes work, lands
        actions.fail = false
        viewModel.add(id)
        val added = assertIs<PickSessionUiState.Result>(viewModel.state.value)
        assertEquals(PickOutcome.ADDED, added.outcomes[id])
        assertFalse(id in added.failed)
    }

    @Test
    fun a_context_that_cannot_be_read_ends_in_failed_not_a_spinner() {
        // Given a session whose context read throws
        val viewModel = PickSessionViewModel(context = { error("no settings") }, engine = engineOver(emptyList()), actions = RecordingNextPickActions(), preferences = FixedPreferences())

        // When it opens
        // Then it shows Failed, whose Retry is reachable, rather than Loading forever
        assertIs<PickSessionUiState.Failed>(viewModel.state.value)
    }

    @Test
    fun a_result_mode_that_cannot_be_read_ends_in_failed_not_a_spinner() {
        // Given a session whose context reads fine but whose result mode read throws
        val viewModel = PickSessionViewModel(context = { noQuestions }, engine = engineOver(emptyList()), actions = RecordingNextPickActions(), preferences = UnreadableResultMode())

        // When it opens
        // Then it shows Failed, whose Retry is reachable, rather than Loading forever
        assertIs<PickSessionUiState.Failed>(viewModel.state.value)
    }

    @Test
    fun a_session_opened_from_a_completion_asks_about_that_title_first() {
        // Given a session opened from the title just finished
        val finished = MediaId.tmdbTv("1399")

        // When it opens
        val asking = assertIs<PickSessionUiState.Asking>(viewModelFromCompletion(finished).state.value)

        // Then the anchor question comes first, and it is about that title
        assertEquals(PickQuestion.ANCHOR, asking.question)
        assertEquals(finished, asking.anchor)
    }

    @Test
    fun another_takes_the_next_pick_from_one_gather_and_does_not_query_the_sources_again() {
        // Given a pool of three, and a counting source that only records how often it is asked
        var gathers = 0
        val pool = listOf(candidate("1"), candidate("2"), candidate("3"))
        val engine = PickEngine(
            sources = listOf(
                PickCandidates { _, _ ->
                    gathers++
                    pool
                },
            ),
            exclusions = PickExclusions { emptySet() },
            history = PickHistoryReader { PickHistory() },
            muting = PickMuting { MutedGenres.NONE },
        )
        val viewModel = PickSessionViewModel(context = { PickContext(length = SessionLength.NONE) }, engine = engine, actions = RecordingNextPickActions(), preferences = FixedPreferences())

        // When the person asks for another pick twice
        viewModel.another()
        viewModel.another()

        // Then every pick came from the one gather that the first pick made
        assertEquals(1, gathers)
        assertIs<PickSessionUiState.Result>(viewModel.state.value)
    }

    @Test
    fun top_picks_keeps_drawing_new_titles_once_the_first_gather_is_used_up() {
        // Given Top Picks over thirty titles, more than one gather keeps
        val viewModel = viewModel((1..30).map { candidate("$it") }, noQuestions, mode = NextPickResultMode.TOP_PICKS)
        val drawn = assertIs<PickSessionUiState.Result>(viewModel.state.value).picks.map { it.candidate.id }.toMutableList()

        // When the person asks for another five times, past the twenty the first gather held
        repeat(5) {
            viewModel.another()
            drawn += assertIs<PickSessionUiState.Result>(viewModel.state.value).picks.map { it.candidate.id }
        }

        // Then all thirty were drawn, each once
        assertEquals(30, drawn.size)
        assertEquals(30, drawn.toSet().size)
    }

    @Test
    fun a_late_answer_to_a_question_already_answered_is_ignored() {
        // Given a quick session that has moved on to its second question, as a second tap lands before the screen recomposes
        val gate = CompletableDeferred<Unit>().apply { complete(Unit) }
        val viewModel = gatedViewModel(gate, listOf(candidate("1")), { PickContext(length = SessionLength.QUICK, online = true, hasBacklog = true) })
        viewModel.answer(PickAnswer.Source(PickSource.EITHER))
        val second = assertIs<PickSessionUiState.Asking>(viewModel.state.value).question

        // When the first question's answer lands a second time
        viewModel.answer(PickAnswer.Source(PickSource.EITHER))

        // Then it is ignored, rather than thrown from the session's question check, and the screen stays on the second question
        assertEquals(second, assertIs<PickSessionUiState.Asking>(viewModel.state.value).question)
    }

    @Test
    fun another_while_a_gather_is_in_flight_starts_no_second_gather() {
        // Given a quick session whose last answer starts a gather that has not returned yet
        val gate = CompletableDeferred<Unit>()
        var gathers = 0
        val pool = listOf(candidate("1"), candidate("2"), candidate("3"))
        val engine = PickEngine(
            sources = listOf(
                PickCandidates { _, _ ->
                    gathers++
                    gate.await()
                    pool
                },
            ),
            exclusions = PickExclusions { emptySet() },
            history = PickHistoryReader { PickHistory() },
            muting = PickMuting { MutedGenres.NONE },
        )
        val viewModel = PickSessionViewModel(
            context = { PickContext(length = SessionLength.QUICK, online = true, hasBacklog = true) },
            engine = engine,
            actions = RecordingNextPickActions(),
            preferences = FixedPreferences(),
        )
        viewModel.answer(PickAnswer.Source(PickSource.EITHER))
        viewModel.answer(PickAnswer.FormatAndTime(type = null, runtime = null))

        // When "another" is tapped twice before the gather lands
        viewModel.another()
        viewModel.another()
        gate.complete(Unit)

        // Then the sources were asked once, and the one gather's picks are the ones shown
        assertEquals(1, gathers)
        assertIs<PickSessionUiState.Result>(viewModel.state.value)
    }

    @Test
    fun another_before_the_session_is_complete_draws_nothing() {
        // Given a session the person stepped back into: its question is open again
        val viewModel = gatedViewModel(CompletableDeferred<Unit>().apply { complete(Unit) }, listOf(candidate("1")), { PickContext(length = SessionLength.QUICK, online = true, hasBacklog = true) })
        viewModel.answer(PickAnswer.Source(PickSource.EITHER))
        assertTrue(viewModel.back())

        // When "another" is tapped
        viewModel.another()

        // Then no pick is drawn over the open question
        assertIs<PickSessionUiState.Asking>(viewModel.state.value)
    }

    private fun PickSessionViewModel.onePick() = assertIs<PickSessionUiState.Result>(state.value).picks.first()

    @Test
    fun the_services_question_offers_only_my_services_when_services_are_known() {
        // Standard length, services known: services come before mood, so the question is the third of four (#815).
        val viewModel = viewModel(listOf(candidate("1")), PickContext(length = SessionLength.STANDARD, servicesKnown = true))

        viewModel.skipQuestion()
        viewModel.skipQuestion()

        val asking = assertIs<PickSessionUiState.Asking>(viewModel.state.value)
        assertEquals(PickQuestion.ERA_AND_SERVICES, asking.question)
        assertTrue(asking.offersServices)
    }

    @Test
    fun the_services_chip_is_absent_when_the_services_are_not_known() {
        val viewModel = viewModel(listOf(candidate("1")), PickContext(length = SessionLength.STANDARD, servicesKnown = false))

        // Without services the era question is the fourth, after mood.
        viewModel.skipQuestion()
        viewModel.skipQuestion()
        viewModel.skipQuestion()

        val asking = assertIs<PickSessionUiState.Asking>(viewModel.state.value)
        assertEquals(PickQuestion.ERA_AND_SERVICES, asking.question)
        assertFalse(asking.offersServices)
    }

    @Test
    fun an_empty_result_under_only_my_services_says_so() {
        // Nothing in the pool is known to be on a service, so the flagged pick comes back empty.
        val viewModel = viewModel(emptyList(), PickContext(length = SessionLength.STANDARD, servicesKnown = true))

        viewModel.skipQuestion()
        viewModel.skipQuestion()
        viewModel.answer(PickAnswer.EraAndServices(null, null, onlyMyServices = true))
        viewModel.skipQuestion()

        assertEquals(PickSessionUiState.NoPick(onlyMyServices = true), viewModel.state.value)
    }

    @Test
    fun an_empty_result_without_the_flag_does_not_mention_services() {
        val viewModel = viewModel(emptyList(), noQuestions)

        assertEquals(PickSessionUiState.NoPick(onlyMyServices = false), viewModel.state.value)
    }
}

/** Preferences whose result mode read fails, as a database read can. The session must still end in Failed. */
private class UnreadableResultMode : NextPickPreferences {
    override val sessionLength: Flow<SessionLength> = flowOf(SessionLength.NONE)
    override val resultMode: Flow<ResultMode> = flow { error("settings unreadable") }

    override suspend fun setSessionLength(length: SessionLength) = Unit

    override suspend fun setResultMode(mode: ResultMode) = Unit
}

/** Preferences that never change: the result mode is the one the test names, the length is "no questions" (the context says the length). */
private class FixedPreferences(mode: NextPickResultMode = NextPickResultMode.ONE_PICK) : NextPickPreferences {
    override val sessionLength: Flow<SessionLength> = flowOf(SessionLength.NONE)
    override val resultMode: Flow<ResultMode> = flowOf(ResultMode.valueOf(mode.name))

    override suspend fun setSessionLength(length: SessionLength) = Unit

    override suspend fun setResultMode(mode: ResultMode) = Unit
}
