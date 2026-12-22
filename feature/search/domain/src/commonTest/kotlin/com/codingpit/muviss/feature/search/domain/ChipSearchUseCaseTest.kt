package com.codingpit.muviss.feature.search.domain

import com.codingpit.muviss.core.common.epochDayOfCivil
import com.codingpit.muviss.models.EpisodeDetails
import com.codingpit.muviss.models.EpisodeId
import com.codingpit.muviss.models.Genre
import com.codingpit.muviss.models.GenreKey
import com.codingpit.muviss.models.Keyword
import com.codingpit.muviss.models.MediaDetails
import com.codingpit.muviss.models.MediaId
import com.codingpit.muviss.models.MediaSummary
import com.codingpit.muviss.models.MediaType
import com.codingpit.muviss.models.MetadataError
import com.codingpit.muviss.models.MutedGenres
import com.codingpit.muviss.models.PagedResult
import com.codingpit.muviss.models.PersonCredit
import com.codingpit.muviss.models.PersonDetails
import com.codingpit.muviss.models.PersonId
import com.codingpit.muviss.models.WatchProviders
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** What a chip search lists (EPIC 55): a filtered browse, or people's shows. */
class ChipSearchUseCaseTest {

    private val greta = PersonId.tmdb("1")
    private val noah = PersonId.tmdb("2")

    private class Repo(val people: Map<PersonId, PersonDetails> = emptyMap(), val films: List<MediaSummary> = emptyList()) : SearchRepository {
        val asked = mutableListOf<String>()

        override suspend fun discoverByChips(type: MediaType, page: Int, filters: ChipFilters): Result<PagedResult<MediaSummary>> {
            asked += "discover"
            return Result.success(PagedResult(films, page, 3))
        }

        override suspend fun person(id: PersonId): Result<PersonDetails> {
            asked += "person"
            return people[id]?.let { Result.success(it) } ?: Result.failure(MetadataError.Offline())
        }

        override suspend fun entities(query: String): FoundEntities {
            asked += query
            return FoundEntities(keywords = listOf(Keyword(1, query)))
        }

        override suspend fun search(query: String, page: Int): Result<PagedResult<MediaSummary>> = error("not used")
        override suspend fun trending(): Result<List<MediaSummary>> = error("not used")
        override suspend fun details(id: MediaId): Result<MediaDetails> = error("not used")
        override suspend fun discover(type: MediaType, page: Int, genreId: String?, excludedGenreIds: Set<String>, fresh: Boolean): Result<PagedResult<MediaSummary>> = error("not used")
        override suspend fun genres(type: MediaType, fresh: Boolean): Result<List<Genre>> = error("not used")
        override suspend fun watchProviders(id: MediaId): Result<WatchProviders> = error("not used")
        override suspend fun recommendations(id: MediaId, page: Int, fresh: Boolean): Result<PagedResult<MediaSummary>> = error("not used")
        override suspend fun similar(id: MediaId, page: Int, fresh: Boolean): Result<PagedResult<MediaSummary>> = error("not used")
        override suspend fun episodeDetails(episodeId: EpisodeId): Result<EpisodeDetails> = error("not used")
    }

    private fun credit(id: Int, votes: Int = 100, rating: Double = 7.5, year: Int = 2015, genre: String = "18") = PersonCredit(
        title = MediaSummary(MediaId.tmdbTv("$id"), "Title $id", rating = rating, genreIds = listOf(genre)),
        acting = true,
        releaseEpochDay = epochDayOfCivil(year, 6, 1),
        voteCount = votes,
    )

    private fun person(id: PersonId, vararg credits: PersonCredit) = id to PersonDetails(id, "Person", credits = credits.toList())

    private fun shows(people: List<PersonId> = listOf(greta), genreIds: Set<String> = emptySet(), decade: Decade? = null, minRating: Int? = null, muted: MutedGenres = MutedGenres.NONE) = ChipPlan.PeoplesShows(people, genreIds, decade, minRating, if (minRating == null) null else SearchChips.MIN_VOTES, muted)

    private suspend fun Repo.ids(plan: ChipPlan) = ChipSearchUseCase(this)(plan).getOrThrow().items.map { it.id.external }

    @Test
    fun a_persons_shows_are_the_ones_they_acted_in_or_made_most_voted_first() = runTest {
        val repo = Repo(mapOf(person(greta, credit(1, votes = 10), credit(2, votes = 90).copy(acting = false), credit(2, votes = 90), credit(3).copy(title = MediaSummary(MediaId.tmdbMovie("3"), "A film")))))

        assertEquals(listOf("2", "1"), repo.ids(shows()))
        assertTrue("discover" !in repo.asked, "TMDB would answer with every show there is")
    }

    @Test
    fun two_people_list_only_the_shows_they_share() = runTest {
        val repo = Repo(mapOf(person(greta, credit(1), credit(2)), person(noah, credit(2), credit(3))))

        assertEquals(listOf("2"), repo.ids(shows(people = listOf(greta, noah))))
    }

    @Test
    fun genre_decade_and_rating_narrow_a_persons_shows() = runTest {
        val repo = Repo(
            mapOf(
                person(
                    greta,
                    credit(1),
                    credit(2, genre = "35"),
                    credit(3, year = 2009),
                    credit(4, rating = 6.9),
                    credit(5, votes = SearchChips.MIN_VOTES - 1),
                    credit(6).copy(releaseEpochDay = null),
                ),
            ),
        )

        assertEquals(listOf("1"), repo.ids(shows(genreIds = setOf("18"), decade = Decade(2010), minRating = 7)))
    }

    @Test
    fun a_person_who_cannot_be_read_fails_the_search() = runTest {
        val answer = ChipSearchUseCase(Repo(mapOf(person(greta, credit(1)))))(shows(people = listOf(greta, noah)))

        assertTrue(answer.exceptionOrNull() is MetadataError.Offline)
    }

    @Test
    fun muted_titles_and_repeats_are_left_out_of_both_kinds() = runTest {
        val talk = MutedGenres(setOf(GenreKey(MediaType.TV, "10767"), GenreKey(MediaType.MOVIE, "99")))
        val film = MediaSummary(MediaId.tmdbMovie("1"), "Film", genreIds = listOf("18"))
        val documentary = MediaSummary(MediaId.tmdbMovie("2"), "Documentary", genreIds = listOf("99"))
        val repo = Repo(mapOf(person(greta, credit(1), credit(2, genre = "10767"))), films = listOf(film, documentary, film))

        assertEquals(listOf("1"), repo.ids(shows(muted = talk)))
        assertEquals(listOf("1"), repo.ids(ChipPlan.Discover(MediaType.MOVIE, ChipFilters(), talk)))
        assertEquals(emptyList(), ChipSearchUseCase(repo)(ChipPlan.Discover(MediaType.MOVIE, ChipFilters(), talk), page = 2, shown = setOf(film.id)).getOrThrow().items)
    }

    @Test
    fun entities_are_looked_up_from_three_characters() = runTest {
        val repo = Repo()
        val find = SearchEntitiesUseCase(repo)

        assertTrue(find(" al ").isEmpty)
        assertEquals(listOf(Keyword(1, "ali")), find(" ali ").keywords)
        assertEquals(listOf("ali"), repo.asked)
    }
}
