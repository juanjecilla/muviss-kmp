package com.codingpit.muviss.feature.search.domain

import kotlin.test.Test
import kotlin.test.assertEquals

/** #1136: "On my services" follows the Lineup, and keeps its usual place in one that does not name it. */
class LineupServicesShelfTest {

    private fun builtin(name: String) = """{"id":"$name","category":"forYou","source":{"kind":"builtin","name":"$name"}}"""
    private val list = """{"id":"classics","category":"editorial","title":{"en":"Classics"},"source":{"kind":"tmdbList","id":1}}"""

    private fun ids(vararg shelves: String): List<String> {
        val read = LineupParser.parse("""{"schemaVersion":1,"shelves":[${shelves.joinToString(",")}]}""") as LineupResult.Readable
        return read.lineup.withMyServices().map { it.id }
    }

    @Test
    fun a_lineup_that_does_not_name_it_shows_it_after_for_you() {
        assertEquals(listOf("classics", "forYou", "myServices", "popularTv"), ids(list, builtin("forYou"), builtin("popularTv")))
    }

    @Test
    fun it_leads_when_there_is_no_for_you_either() {
        assertEquals(listOf("myServices", "classics"), ids(list))
    }

    @Test
    fun a_lineup_that_names_it_decides_where_it_goes() {
        assertEquals(listOf("forYou", "classics", "myServices"), ids(builtin("forYou"), list, builtin("myServices")))
    }
}
