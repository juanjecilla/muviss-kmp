package com.codingpit.muviss.feature.search.domain

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** The app and `scripts/lineup/validate.sh` read the same format: the checked-in files hold the two together. */
class LineupSamplesTest {
    private val root = generateSequence(File("").absoluteFile) { it.parentFile }.first { File(it, "settings.gradle.kts").exists() }

    private fun read(file: File) = LineupParser.parse(file.readText()) { set -> file.resolveSibling(set).takeIf(File::exists)?.readText() }

    private fun shelves(path: String) = assertIs<LineupResult.Readable>(read(root.resolve(path)), path).lineup.shelves

    @Test
    fun `every shelf of the sample and of the published lineup is read`() {
        // The published file lands in its own PR, so it is read once it is there.
        val published = listOf("website/public/lineup/v1.json").filter { root.resolve(it).exists() }
        (listOf("docs/samples/lineup/v1.json", "docs/samples/lineup/people.json", "docs/samples/lineup/edge/year-wrap.json") + published).forEach { path ->
            val ids = Json.parseToJsonElement(root.resolve(path).readText()).jsonObject.getValue("shelves").jsonArray.map { it.jsonObject.getValue("id").toString().trim('"') }
            assertEquals(ids, shelves(path).map { it.id }, path)
        }
    }

    @Test
    fun `the broken samples lose their broken shelves only`() {
        listOf("invalid-shelves", "unknown-kind").forEach { assertEquals(listOf("still-renders"), shelves("docs/samples/lineup/edge/$it.json").map { shelf -> shelf.id }, it) }
        assertEquals(LineupResult.NewerFormat, read(root.resolve("docs/samples/lineup/edge/higher-major.json")))
    }
}
