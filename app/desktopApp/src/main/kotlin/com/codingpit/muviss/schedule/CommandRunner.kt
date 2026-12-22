package com.codingpit.muviss.schedule

import java.io.IOException
import java.util.concurrent.TimeUnit

/** Runs one OS tool. A seam so that no test registers or notifies anything on the machine that runs it. */
fun interface CommandRunner {
    /** True when the command ran and exited 0. */
    fun run(command: List<String>, environment: Map<String, String>): Boolean

    fun run(command: List<String>): Boolean = run(command, emptyMap())
}

object ProcessCommandRunner : CommandRunner {
    private const val TIMEOUT_SECONDS = 30L

    override fun run(command: List<String>, environment: Map<String, String>): Boolean = try {
        val process = ProcessBuilder(command)
            .apply { environment().putAll(environment) }
            // Discarded rather than piped: an unread pipe can fill and block the tool.
            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .start()
        if (process.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
            process.exitValue() == 0
        } else {
            process.destroyForcibly()
            false
        }
    } catch (_: IOException) {
        // The tool is not there: a Linux without systemd or notify-send, say.
        false
    }
}
