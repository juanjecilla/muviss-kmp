package com.codingpit.muviss.feature.search.domain

import com.codingpit.muviss.core.common.AppClock
import com.codingpit.muviss.core.common.erase.DataEraseFence
import com.codingpit.muviss.models.EpisodeDetails
import com.codingpit.muviss.models.EpisodeId
import com.codingpit.muviss.models.Genre
import com.codingpit.muviss.models.GenreKey
import com.codingpit.muviss.models.MediaDetails
import com.codingpit.muviss.models.MediaId
import com.codingpit.muviss.models.MediaSummary
import com.codingpit.muviss.models.MediaType
import com.codingpit.muviss.models.MutedGenres
import com.codingpit.muviss.models.PagedResult
import com.codingpit.muviss.models.PersonCredit
import com.codingpit.muviss.models.PersonDetails
import com.codingpit.muviss.models.PersonId
import com.codingpit.muviss.models.PersonSummary
import com.codingpit.muviss.models.WatchProviders
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DiscoverShelvesTest {

    private class Clock(var now: Long = 100 * DAY) : AppClock {
        override fun nowEpochMs(): Long = now
        override fun utcOffsetMsAt(epochMs: Long): Long = 0
    }

    private class Lineups(var shelves: List<Shelf>, var region: String = "ES") : LineupRepository {
        override fun region(): String = region
        override suspend fun lineup() = Lineup(shelves)
        override suspend fun refreshIfStale() = Unit
    }

    private class Cache : DiscoverCache {
        val pages = mutableMapOf<Triple<ShelfKey, Int, String>, Saved<PagedResult<MediaSummary>>>()
        var language = "en-US"
        override fun language(): String = language
        override suspend fun genres(type: MediaType, language: String): Saved<List<Genre>>? = null
        override suspend fun saveGenres(type: MediaType, genres: List<Genre>, fetchedAtEpochMs: Long, language: String) = Unit
        override suspend fun popular(type: MediaType, page: Int, language: String): Saved<PagedResult<MediaSummary>>? = null
        override suspend fun savePopular(type: MediaType, page: Int, result: PagedResult<MediaSummary>, fetchedAtEpochMs: Long, language: String) = Unit
        override suspend fun shelf(key: ShelfKey, page: Int, language: String) = pages[Triple(key, page, language)]
        override suspend fun saveShelf(key: ShelfKey, page: Int, result: PagedResult<MediaSummary>, fetchedAtEpochMs: Long, language: String) {
            pages[Triple(key, page, language)] = Saved(result, fetchedAtEpochMs)
        }
        override suspend fun pruneShelves(olderThanEpochMs: Long) {
            pages.entries.removeAll { it.value.fetchedAtEpochMs < olderThanEpochMs }
        }
    }

    private class Repository(var answer: suspend (Int) -> Result<PagedResult<MediaSummary>>) : SearchRepository {
        val asked = mutableListOf<Int>()
        var person: PersonDetails? = null
        var people: Result<List<PersonSummary>> = Result.success(emptyList())
        var askedPeople = 0
        override suspend fun trendingPeople(window: ShelfTrendingWindow): Result<List<PersonSummary>> {
            askedPeople++
            return people
        }
        override suspend fun shelf(source: ShelfSource, page: Int): Result<PagedResult<MediaSummary>> {
            asked += page
            return answer(page)
        }
        override suspend fun person(id: PersonId): Result<PersonDetails> = Result.success(person!!)
        override suspend fun search(query: String, page: Int): Result<PagedResult<MediaSummary>> = error("unused")
        override suspend fun trending(): Result<List<MediaSummary>> = error("unused")
        override suspend fun details(id: MediaId): Result<MediaDetails> = error("unused")
        override suspend fun discover(type: MediaType, page: Int, genreId: String?, excludedGenreIds: Set<String>, fresh: Boolean): Result<PagedResult<MediaSummary>> = error("unused")
        override suspend fun genres(type: MediaType, fresh: Boolean): Result<List<Genre>> = error("unused")
        override suspend fun watchProviders(id: MediaId): Result<WatchProviders> = error("unused")
        override suspend fun recommendations(id: MediaId, page: Int, fresh: Boolean): Result<PagedResult<MediaSummary>> = error("unused")
        override suspend fun similar(id: MediaId, page: Int, fresh: Boolean): Result<PagedResult<MediaSummary>> = error("unused")
        override suspend fun episodeDetails(episodeId: EpisodeId): Result<EpisodeDetails> = error("unused")
    }

    private val clock = Clock()
    private val cache = Cache()
    private val erasures = DataEraseFence()
    private val repository = Repository { page -> Result.success(films(1..20, page = page)) }
    private val shelf = shelf("classics", ShelfSource.TmdbList(1))
    private val lineups = Lineups(listOf(shelf))
    private val shelves = DiscoverShelves(lineups, repository, cache, clock, erasures)
    private val horrorMuted = MutedGenres(setOf(GenreKey(MediaType.MOVIE, HORROR)))

    private fun shelf(id: String, source: ShelfSource, window: ShelfWindow? = null, regions: Set<String> = emptySet()) = Shelf(id, ShelfCategory.EDITORIAL, mapOf("en" to id), window, regions, source, sourceKey = source.toString())

    @Test
    fun only_the_shelves_of_today_and_of_the_region_are_on_show_in_order() = runTest {
        lineups.shelves = listOf(
            shelf("over", ShelfSource.TmdbList(1), window = ShelfWindow.Once(null, 99)),
            shelf("today", ShelfSource.TmdbList(1), window = ShelfWindow.Once(100, 100)),
            shelf("elsewhere", ShelfSource.TmdbList(1), regions = setOf("US")),
            shelf("always", ShelfSource.TmdbList(1)),
        )

        assertEquals(listOf("today", "always"), shelves.onShow().map { it.id })
    }

    @Test
    fun a_shelf_is_asked_for_once_until_its_copy_is_past_its_time() = runTest {
        shelves.load(shelf, MutedGenres.NONE)
        shelves.load(shelf, MutedGenres.NONE)
        assertEquals(listOf(1), repository.asked)

        clock.now += DiscoverFeed.TTL_MS + 1
        shelves.load(shelf, MutedGenres.NONE)
        assertEquals(listOf(1, 1), repository.asked)

        shelves.load(shelf, MutedGenres.NONE, forced = true)
        assertEquals(listOf(1, 1, 1), repository.asked)
    }

    @Test
    fun an_edited_source_another_region_and_another_language_are_each_a_new_shelf() = runTest {
        shelves.load(shelf, MutedGenres.NONE)
        shelves.load(shelf.copy(sourceKey = "edited"), MutedGenres.NONE)
        lineups.region = "US"
        shelves.load(shelf, MutedGenres.NONE)
        cache.language = "es-ES"
        shelves.load(shelf, MutedGenres.NONE)

        assertEquals(4, repository.asked.size)
    }

    @Test
    fun a_mute_is_applied_to_the_stored_copy_and_lifting_it_brings_the_titles_back() = runTest {
        repository.answer = { Result.success(films(1..13, page = 1, total = 1, genre = HORROR).let { it.copy(items = it.items + films(20..32).items) }) }

        assertEquals(13, shelves.load(shelf, horrorMuted).getOrThrow().size)
        assertEquals(26, shelves.stored(shelf, MutedGenres.NONE).size)
        assertEquals(listOf(1), repository.asked)
    }

    @Test
    fun a_shelf_thinned_by_muting_reads_more_pages_within_its_budget() = runTest {
        repository.answer = { page -> Result.success(films(page * 100..page * 100 + 1, page = page, total = 9).let { it.copy(items = it.items + films(1..18, genre = HORROR).items) }) }

        assertEquals(6, shelves.load(shelf, horrorMuted).getOrThrow().size)
        assertEquals(listOf(1, 2, 3), repository.asked)
    }

    @Test
    fun a_shelf_left_with_fewer_than_six_titles_hides() = runTest {
        repository.answer = { Result.success(films(1..5, total = 1)) }
        assertEquals(emptyList(), shelves.load(shelf, MutedGenres.NONE).getOrThrow())

        repository.answer = { Result.success(films(1..6, total = 1)) }
        assertEquals(6, shelves.load(shelf, MutedGenres.NONE, forced = true).getOrThrow().size)
    }

    @Test
    fun a_failed_request_keeps_the_stored_copy_and_fails_only_with_none() = runTest {
        repository.answer = { Result.failure(IllegalStateException()) }
        assertTrue(shelves.load(shelf, MutedGenres.NONE).isFailure)

        repository.answer = { Result.success(films(1..20)) }
        shelves.load(shelf, MutedGenres.NONE)
        clock.now += DAY
        repository.answer = { Result.failure(IllegalStateException()) }

        assertEquals(20, shelves.load(shelf, MutedGenres.NONE).getOrThrow().size)
        assertEquals(20, shelves.stored(shelf, MutedGenres.NONE).size)
    }

    @Test
    fun an_answer_that_lands_after_delete_all_data_is_not_stored() = runTest {
        repository.answer = {
            erasures.erase { cache.pages.clear() }
            Result.success(films(1..20))
        }

        assertEquals(20, shelves.load(shelf, MutedGenres.NONE).getOrThrow().size)
        assertTrue(cache.pages.isEmpty())
    }

    @Test
    fun copies_a_month_old_go_when_a_shelf_is_stored() = runTest {
        shelves.load(shelf.copy(id = "halloween"), MutedGenres.NONE)
        clock.now += 31 * DAY
        shelves.load(shelf, MutedGenres.NONE)

        assertEquals(listOf("classics"), cache.pages.keys.map { it.first.shelfId })
    }

    @Test
    fun a_grid_reads_past_the_rows_pages_without_storing_them() = runTest {
        repository.answer = { page -> Result.success(films(page * 100..page * 100 + 19, page = page, total = 9)) }

        assertEquals(20, shelves.gridPage(shelf, 4, MutedGenres.NONE).getOrThrow().items.size)
        assertTrue(cache.pages.isEmpty())
        shelves.gridPage(shelf, 1, MutedGenres.NONE)
        assertEquals(1, cache.pages.size)
    }

    @Test
    fun a_person_shelf_is_their_released_work_in_the_department_best_known_first() = runTest {
        fun credit(id: Int, job: String?, votes: Int, day: Long? = 1) = PersonCredit(film(id), job = job, acting = job == null, releaseEpochDay = day, voteCount = votes)
        repository.person = PersonDetails(
            PersonId.tmdb("6817"),
            "Agnès Varda",
            knownForDepartment = "Directing",
            credits = (1..6).map { credit(it, "Director", votes = it) } + credit(7, "Producer", 99) + credit(8, null, 99) + credit(9, "Director", 99, day = 101) + credit(10, "Director", 99, day = null),
        )
        fun ids(department: PersonDepartment?) = shelf("person", ShelfSource.Person(PersonId.tmdb("6817"), department))

        assertEquals((6 downTo 1).map { film(it) }, shelves.load(ids(PersonDepartment.DIRECTING), MutedGenres.NONE).getOrThrow())
        assertEquals(7, shelves.load(ids(null), MutedGenres.NONE).getOrThrow().size)
    }

    private val faces = shelf("faces", ShelfSource.TrendingPeople(ShelfTrendingWindow.WEEK))

    private fun people(count: Int) = Result.success((1..count).map { PersonSummary(PersonId.tmdb("$it"), "Person $it") })

    @Test
    fun a_people_shelf_is_held_in_memory_for_its_time_and_never_stored() = runTest {
        repository.people = people(20)
        assertEquals(20, shelves.loadPeople(faces).getOrThrow().size)
        shelves.loadPeople(faces)
        assertEquals(1, repository.askedPeople)
        assertEquals(20, shelves.heldPeople(faces).size)
        assertTrue(cache.pages.isEmpty())

        clock.now += DiscoverFeed.TTL_MS + 1
        shelves.loadPeople(faces)
        shelves.loadPeople(faces, forced = true)
        assertEquals(3, repository.askedPeople)
    }

    @Test
    fun a_failed_people_request_keeps_the_held_faces_and_fails_only_with_none() = runTest {
        repository.people = Result.failure(IllegalStateException())
        assertTrue(shelves.loadPeople(faces).isFailure)

        repository.people = people(20)
        shelves.loadPeople(faces)
        repository.people = Result.failure(IllegalStateException())

        assertEquals(20, shelves.loadPeople(faces, forced = true).getOrThrow().size)
    }

    @Test
    fun a_people_shelf_with_fewer_than_six_faces_hides() = runTest {
        repository.people = people(5)
        assertEquals(emptyList(), shelves.loadPeople(faces).getOrThrow())

        repository.people = people(6)
        assertEquals(6, shelves.loadPeople(faces, forced = true).getOrThrow().size)
    }

    private companion object {
        const val DAY = 86_400_000L
        const val HORROR = "27"

        fun film(id: Int, genre: String? = null) = MediaSummary(MediaId.tmdbMovie("$id"), "Film $id", genreIds = listOfNotNull(genre))

        fun films(ids: IntRange, page: Int = 1, total: Int = 5, genre: String? = null) = PagedResult(ids.map { film(it, genre) }, page = page, totalPages = total)
    }
}
