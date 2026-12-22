package com.codingpit.muviss.notifications

import com.codingpit.muviss.schedule.CommandRunner
import com.codingpit.muviss.schedule.DesktopOs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A title is TMDB's text, so it must never end up inside anything an interpreter reads as code. */
class SystemNotifierTest {

    private val hostile = "-n \"; do shell script \$(rm x) <b>"
    private val commands = mutableListOf<List<String>>()
    private val runner = CommandRunner { command ->
        commands += command
        true
    }

    private fun send(os: DesktopOs): List<String> {
        SystemNotifier(os, runner).send(EpisodeNotification(hostile, hostile))
        return commands.single()
    }

    @Test
    fun `macOS passes the text as arguments after the end of options`() {
        val command = send(DesktopOs.MAC)

        assertEquals(listOf("--", hostile, hostile), command.takeLast(3))
        assertTrue(command.dropLast(3).none { hostile in it })
    }

    @Test
    fun `Linux passes the text as arguments and escapes the body markup`() {
        val command = send(DesktopOs.LINUX)

        assertEquals(listOf("--", hostile, "-n \"; do shell script \$(rm x) &lt;b&gt;"), command.takeLast(3))
    }

    @Test
    fun `Windows posts nothing`() {
        assertFalse(SystemNotifier(DesktopOs.WINDOWS, runner).send(EpisodeNotification(hostile, hostile)))
        assertTrue(commands.isEmpty())
    }
}
