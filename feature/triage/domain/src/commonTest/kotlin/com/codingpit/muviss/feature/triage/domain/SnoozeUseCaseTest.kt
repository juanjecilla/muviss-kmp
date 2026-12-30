package com.codingpit.muviss.feature.triage.domain

import com.codingpit.muviss.core.common.epochDayOfCivil
import com.codingpit.muviss.core.common.epochMsAtStartOfDay
import com.codingpit.muviss.core.common.flags.SnoozePeriod
import com.codingpit.muviss.core.common.flags.SnoozePlacement
import com.codingpit.muviss.core.common.todayEpochDay
import com.codingpit.muviss.core.testing.FakeClock
import com.codingpit.muviss.models.MediaId
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * EPIC 42, ADR 0023. What has to hold is the distinction the ADR is about: a
 * Snooze records that the user did *not* decide, so it writes no decision, no
 * collection row and no ticks — and it comes back.
 */
class SnoozeUseCaseTest {

    private val clock = FakeClock(NOW_EPOCH_MS)
    private val today = clock.todayEpochDay()

    @Test
    fun snoozing_writes_no_decision_and_nothing_to_the_collection() = runTest {
        val decisions = FakeTriageDecisionRepository()
        val collection = FakeCollectionApi()
        val progress = FakeProgressApi()
        val snoozes = FakeTriageSnoozeRepository()

        SnoozeUseCase(snoozes, clock).invoke(movie("1"), dueAtEpochDay = today + 7)

        assertEquals(1, snoozes.snoozes.value.size)
        assertTrue(decisions.observeDecidedIds().first().isEmpty())
        assertTrue(collection.added.isEmpty())
        assertTrue(progress.ticked.isEmpty())
    }

    @Test
    fun the_stored_period_decides_the_due_date() {
        val snooze = SnoozeUseCase(FakeTriageSnoozeRepository(), clock)

        assertEquals(today + 7, snooze.dueDateFor(SnoozePeriod.ONE_WEEK))
        assertEquals(today + 30, snooze.dueDateFor(SnoozePeriod.ONE_MONTH))
        assertEquals(today + 90, snooze.dueDateFor(SnoozePeriod.THREE_MONTHS))
        // Not a duration — it is the mode that asks, so it has no date of its own.
        assertNull(snooze.dueDateFor(SnoozePeriod.ASK_EACH_TIME))
    }

    @Test
    fun due_dates_count_the_local_day_not_the_utc_day() {
        // Given UTC+2 and 22:30 UTC on 1 Nov, which is 00:30 on 2 Nov for the person
        val localClock = FakeClock(
            epochMsAtStartOfDay(epochDayOfCivil(2026, 11, 1)) + 22 * 3_600_000L + 30 * 60_000L,
            utcOffsetMs = 2 * 3_600_000L,
        )
        val snooze = SnoozeUseCase(FakeTriageSnoozeRepository(), localClock)

        // Then the picker's floor and a one-week Snooze both start from 2 Nov, not 1 Nov
        assertEquals(epochDayOfCivil(2026, 11, 2), snooze.todayEpochDay())
        assertEquals(epochDayOfCivil(2026, 11, 9), snooze.dueDateFor(SnoozePeriod.ONE_WEEK))
    }

    @Test
    fun today_epoch_day_reads_straight_off_the_clock() {
        val snooze = SnoozeUseCase(FakeTriageSnoozeRepository(), clock)

        // The custom date picker's only clock read — everything else about it
        // (which day is selected, which month is visible) stays in the screen.
        assertEquals(today, snooze.todayEpochDay())
    }

    @Test
    fun a_snoozed_title_stays_out_of_the_deck_until_it_is_due() = runTest {
        val snoozes = FakeTriageSnoozeRepository()
        val card = movie("1")
        SnoozeUseCase(snoozes, clock).invoke(card, dueAtEpochDay = today + 7)

        val loadDeck = LoadDeckUseCase(
            loader = DeckLoader(FakeDeckSource(moviePages = listOf(listOf(card, movie("2"))))),
            repository = FakeTriageDecisionRepository(),
            snoozes = snoozes,
            collectionApi = FakeCollectionApi(),
            clock = clock,
        )

        val batch = loadDeck(DeckFilter(), DeckCursor()).getOrThrow()
        assertTrue(batch.cards.none { it.id == card.id }, "a pending snooze must not be offered")
    }

    @Test
    fun a_due_snooze_comes_back_with_the_card_it_was_stored_with() = runTest {
        val snoozes = FakeTriageSnoozeRepository()
        val card = movie("1", title = "The Matrix")
        SnoozeUseCase(snoozes, clock).invoke(card, dueAtEpochDay = today)

        val loadDeck = LoadDeckUseCase(
            loader = DeckLoader(FakeDeckSource(moviePages = listOf(emptyList()))),
            repository = FakeTriageDecisionRepository(),
            snoozes = snoozes,
            collectionApi = FakeCollectionApi(),
            clock = clock,
        )

        val batch = loadDeck(DeckFilter(), DeckCursor(), placement = SnoozePlacement.FIRST).getOrThrow()

        // Straight off the stored snapshot: the catalogue returned nothing, so
        // there was nowhere else this card could have come from.
        assertEquals(listOf("The Matrix"), batch.cards.map { it.title })
    }

    @Test
    fun a_snooze_due_on_the_local_day_comes_back_before_the_utc_day_reaches_it() = runTest {
        // Given UTC+2 and 00:30 local on 2 Nov, which is still 1 Nov in UTC
        val localClock = FakeClock(
            epochMsAtStartOfDay(epochDayOfCivil(2026, 11, 1)) + 22 * 3_600_000L + 30 * 60_000L,
            utcOffsetMs = 2 * 3_600_000L,
        )
        val snoozes = FakeTriageSnoozeRepository()
        val card = movie("1", title = "The Matrix")
        SnoozeUseCase(snoozes, localClock).invoke(card, dueAtEpochDay = epochDayOfCivil(2026, 11, 2))

        val loadDeck = LoadDeckUseCase(
            loader = DeckLoader(FakeDeckSource(moviePages = listOf(emptyList()))),
            repository = FakeTriageDecisionRepository(),
            snoozes = snoozes,
            collectionApi = FakeCollectionApi(),
            clock = localClock,
        )

        // When the deck loads, the Snooze is due on the person's day and returns
        val batch = loadDeck(DeckFilter(), DeckCursor(), placement = SnoozePlacement.FIRST).getOrThrow()

        assertEquals(listOf("The Matrix"), batch.cards.map { it.title })
    }

    @Test
    fun a_snooze_overtaken_by_a_real_decision_is_retired_rather_than_shown() = runTest {
        val snoozes = FakeTriageSnoozeRepository()
        val card = movie("1")
        SnoozeUseCase(snoozes, clock).invoke(card, dueAtEpochDay = today)

        // The user ruled on it from the Detail screen while it waited.
        val decisions = FakeTriageDecisionRepository()
        decisions.record(TriageDecision.of(card, com.codingpit.muviss.feature.triage.api.TriageVerdict.SKIP, nowEpochMs = 1L, resolved = true))

        val loadDeck = LoadDeckUseCase(
            loader = DeckLoader(FakeDeckSource(moviePages = listOf(listOf(movie("2"))))),
            repository = decisions,
            snoozes = snoozes,
            collectionApi = FakeCollectionApi(),
            clock = clock,
        )

        val batch = loadDeck(DeckFilter(), DeckCursor(), placement = SnoozePlacement.FIRST).getOrThrow()

        assertTrue(batch.cards.none { it.id == card.id })
        // Soft-deleted, not merely skipped over: the question is gone, so the
        // row should stop travelling between devices too.
        assertEquals(listOf(card.id), snoozes.unsnoozed)
    }

    @Test
    fun unsnoozing_makes_the_title_deck_eligible_again() = runTest {
        val snoozes = FakeTriageSnoozeRepository()
        val card = movie("1")
        SnoozeUseCase(snoozes, clock).invoke(card, dueAtEpochDay = today + 90)

        UnsnoozeUseCase(snoozes).invoke(card.id)

        assertTrue(snoozes.observeSnoozedIds().first().isEmpty())
    }

    @Test
    fun a_refresh_whose_write_fails_still_shows_the_fresh_card() = runTest {
        val snoozes = FakeTriageSnoozeRepository()
        SnoozeUseCase(snoozes, clock).invoke(movie("1", title = "Old title"), dueAtEpochDay = today)
        snoozes.failRefresh = true
        val source = FakeDeckSource(moviePages = listOf(emptyList()))
        source.summaries = mapOf(MediaId.tmdbMovie("1") to movie("1", title = "New title"))

        val batch = loadDeck(snoozes, source)(DeckFilter(), DeckCursor(), placement = SnoozePlacement.FIRST).getOrThrow()

        assertEquals(listOf("New title"), batch.cards.map { it.title })
        assertEquals("Old title", snoozes.snoozes.value.getValue(MediaId.tmdbMovie("1")).title, "the failed write stores nothing")
    }

    @Test
    fun a_slow_lookup_does_not_discard_a_sibling_that_answered_in_time() = runTest {
        val snoozes = FakeTriageSnoozeRepository()
        SnoozeUseCase(snoozes, clock).invoke(movie("1", title = "Slow old"), dueAtEpochDay = today)
        SnoozeUseCase(snoozes, clock).invoke(movie("2", title = "Fast old"), dueAtEpochDay = today)
        val source = FakeDeckSource()
        source.summaries = mapOf(
            MediaId.tmdbMovie("1") to movie("1", title = "Slow new"),
            MediaId.tmdbMovie("2") to movie("2", title = "Fast new"),
        )
        source.slowSummaries[MediaId.tmdbMovie("1")] = DeckLoader.REFRESH_BUDGET_MS * 2
        val due = snoozes.snoozes.value.values.toList()

        val cards = DeckLoader(source).currentCards(due)

        assertEquals(setOf(MediaId.tmdbMovie("2")), cards.keys, "only the lookup past its deadline falls back")
        assertEquals("Fast new", cards.getValue(MediaId.tmdbMovie("2")).title)
    }

    @Test
    fun an_overview_only_change_is_refreshed_and_written() = runTest {
        val snoozes = FakeTriageSnoozeRepository()
        SnoozeUseCase(snoozes, clock).invoke(movie("1", title = "Same").copy(overview = "Old overview"), dueAtEpochDay = today)
        val source = FakeDeckSource(moviePages = listOf(emptyList()))
        source.summaries = mapOf(MediaId.tmdbMovie("1") to movie("1", title = "Same").copy(overview = "New overview"))

        val batch = loadDeck(snoozes, source)(DeckFilter(), DeckCursor(), placement = SnoozePlacement.FIRST).getOrThrow()

        assertEquals("New overview", batch.cards.single().overview)
        assertEquals("New overview", snoozes.snoozes.value.getValue(MediaId.tmdbMovie("1")).overview)
    }

    private fun loadDeck(snoozes: FakeTriageSnoozeRepository, source: FakeDeckSource) = LoadDeckUseCase(
        loader = DeckLoader(source),
        repository = FakeTriageDecisionRepository(),
        snoozes = snoozes,
        collectionApi = FakeCollectionApi(),
        clock = clock,
    )

    @Test
    fun a_due_snooze_shows_the_card_as_it_is_now_and_writes_it_back() = runTest {
        val snoozes = FakeTriageSnoozeRepository()
        SnoozeUseCase(snoozes, clock).invoke(movie("1", title = "Old title"), dueAtEpochDay = today)
        val source = FakeDeckSource(moviePages = listOf(emptyList()))
        source.summaries = mapOf(MediaId.tmdbMovie("1") to movie("1", title = "New title"))

        val batch = loadDeck(snoozes, source)(DeckFilter(), DeckCursor(), placement = SnoozePlacement.FIRST).getOrThrow()

        assertEquals(listOf("New title"), batch.cards.map { it.title })
        assertEquals("New title", snoozes.snoozes.value.getValue(MediaId.tmdbMovie("1")).title)
        assertEquals(1, snoozes.refreshed.size)
    }

    @Test
    fun a_failed_refresh_shows_the_stored_card_and_writes_nothing() = runTest {
        val snoozes = FakeTriageSnoozeRepository()
        SnoozeUseCase(snoozes, clock).invoke(movie("1", title = "Stored"), dueAtEpochDay = today)
        val source = FakeDeckSource(moviePages = listOf(emptyList())) // no summaries: every lookup fails

        val batch = loadDeck(snoozes, source)(DeckFilter(), DeckCursor(), placement = SnoozePlacement.FIRST).getOrThrow()

        assertEquals(listOf("Stored"), batch.cards.map { it.title })
        assertTrue(snoozes.refreshed.isEmpty())
    }

    @Test
    fun an_unchanged_card_is_not_written_back() = runTest {
        val snoozes = FakeTriageSnoozeRepository()
        SnoozeUseCase(snoozes, clock).invoke(movie("1", title = "Same"), dueAtEpochDay = today)
        val source = FakeDeckSource(moviePages = listOf(emptyList()))
        source.summaries = mapOf(MediaId.tmdbMovie("1") to movie("1", title = "Same"))

        loadDeck(snoozes, source)(DeckFilter(), DeckCursor(), placement = SnoozePlacement.FIRST).getOrThrow()

        assertEquals(listOf(MediaId.tmdbMovie("1")), source.summaryRequests)
        assertTrue(snoozes.refreshed.isEmpty())
    }

    @Test
    fun only_the_snoozes_a_batch_can_carry_are_looked_up() = runTest {
        val snoozes = FakeTriageSnoozeRepository()
        val snooze = SnoozeUseCase(snoozes, clock)
        snooze.invoke(movie("1", title = "A"), dueAtEpochDay = today)
        snooze.invoke(movie("2", title = "B"), dueAtEpochDay = today)
        snooze.invoke(movie("3", title = "C"), dueAtEpochDay = today)
        val source = FakeDeckSource(moviePages = listOf(emptyList()))
        source.summaries = listOf("1", "2", "3").associate { MediaId.tmdbMovie(it) to movie(it, title = "New $it") }

        val batch = loadDeck(snoozes, source)(DeckFilter(), DeckCursor(), placement = SnoozePlacement.FIRST).getOrThrow()

        assertEquals(DeckLoader.MAX_SNOOZES_PER_BATCH, source.summaryRequests.size)
        // The title past the cap keeps its stored card until it reaches the front.
        assertEquals(listOf("New 1", "New 2", "C"), batch.cards.map { it.title })
    }

    @Test
    fun a_refresh_that_outlasts_its_budget_is_abandoned_for_the_stored_card() = runTest {
        val snoozes = FakeTriageSnoozeRepository()
        SnoozeUseCase(snoozes, clock).invoke(movie("1", title = "Stored"), dueAtEpochDay = today)
        val source = FakeDeckSource(moviePages = listOf(emptyList()))
        source.summaries = mapOf(MediaId.tmdbMovie("1") to movie("1", title = "Late"))
        source.summaryDelayMs = DeckLoader.REFRESH_BUDGET_MS + 1_000L

        val batch = loadDeck(snoozes, source)(DeckFilter(), DeckCursor(), placement = SnoozePlacement.FIRST).getOrThrow()

        assertEquals(listOf("Stored"), batch.cards.map { it.title })
        assertTrue(snoozes.refreshed.isEmpty())
    }
}
