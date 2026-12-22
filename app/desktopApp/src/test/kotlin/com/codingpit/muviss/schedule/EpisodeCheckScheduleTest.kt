package com.codingpit.muviss.schedule

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Install, repair, remove, and when each happens. The runner only records, so nothing is registered. */
class EpisodeCheckScheduleTest {

    private val directory = createTempDirectory("muviss-schedule").toFile()
    private val file = File(directory, "nested/job")
    private val ran = mutableListOf<String>()
    private var refuses = emptySet<String>()
    private val runner = CommandRunner { command, _ ->
        ran += command.single()
        command.single() !in refuses
    }
    private val definition = ScheduleDefinition(
        files = listOf(DefinitionFile(file, "v2".encodeToByteArray())),
        register = listOf(ScheduleCommand(listOf("reload"), required = false), ScheduleCommand(listOf("register"))),
        unregister = listOf(ScheduleCommand(listOf("unregister"), required = false)),
        afterRemoval = listOf(ScheduleCommand(listOf("tidy"))),
    )
    private val schedule = EpisodeCheckSchedule(definition, runner)

    private fun follow(vararg values: Boolean) = runBlocking {
        followNotificationsSetting(flowOf(*values.toTypedArray()), schedule, Dispatchers.Unconfined)
    }

    private fun installStale() {
        file.parentFile.mkdirs()
        file.writeText("v1")
    }

    @Test
    fun `notifications already on at startup register nothing`() {
        follow(true)

        assertFalse(file.exists())
        assertEquals(emptyList(), ran)
    }

    @Test
    fun `turning notifications on registers`() {
        follow(false, true)

        assertContentEquals("v2".encodeToByteArray(), file.readBytes())
        assertEquals(listOf("reload", "register"), ran)
    }

    @Test
    fun `the same value twice registers once`() {
        follow(false, true, true)

        assertEquals(listOf("reload", "register"), ran)
    }

    @Test
    fun `turning notifications off removes`() {
        follow(false, true, false)

        assertFalse(file.exists())
        assertEquals(listOf("reload", "register", "unregister", "tidy"), ran)
    }

    @Test
    fun `startup with notifications off removes a leftover`() {
        installStale()

        follow(false)

        assertFalse(file.exists())
        assertEquals(listOf("unregister", "tidy"), ran)
    }

    @Test
    fun `startup repairs a stale registration and leaves a current one alone`() {
        installStale()
        follow(true)
        assertEquals("v2", file.readText())
        assertEquals(listOf("reload", "register"), ran)

        ran.clear()
        follow(true)
        assertEquals(emptyList(), ran)
    }

    @Test
    fun `a refused repair is tried again at the next startup`() {
        installStale()
        refuses = setOf("register")
        follow(true)
        assertEquals("v1", file.readText())

        refuses = emptySet()
        follow(true)

        assertEquals("v2", file.readText())
    }

    @Test
    fun `a refused registration leaves nothing behind`() {
        refuses = setOf("register")

        assertFalse(schedule.install())

        assertFalse(schedule.isInstalled)
    }

    @Test
    fun `a refused optional step is not a failure`() {
        refuses = setOf("reload")

        assertTrue(schedule.install())

        assertTrue(schedule.isInstalled)
    }

    @Test
    fun `removing what was never installed runs nothing`() {
        schedule.remove()

        assertEquals(emptyList(), ran)
    }
}
