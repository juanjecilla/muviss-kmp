package com.codingpit.muviss.notifications

import com.codingpit.muviss.schedule.CommandRunner
import com.codingpit.muviss.schedule.DesktopOs
import java.util.Base64

/**
 * Posts a notification from a process with no tray icon (ADR 0042). Titles come from TMDB, so they only ever
 * travel as arguments or environment values, never inside script source.
 */
class SystemNotifier(private val os: DesktopOs, private val runner: CommandRunner, private val environment: Map<String, String>) {

    fun send(notification: EpisodeNotification): Boolean {
        val (title, message) = notification
        return when (os) {
            DesktopOs.MAC -> runner.run(
                listOf(
                    "/usr/bin/osascript",
                    "-e",
                    "on run argv",
                    "-e",
                    "display notification (item 1 of argv) with title (item 2 of argv)",
                    "-e",
                    "end run",
                    // Ends osascript's own options, so a title starting with "-" stays a title.
                    "--",
                    message,
                    title,
                ),
            )

            // Some servers read the body as markup.
            DesktopOs.LINUX -> runner.run(listOf("notify-send", "--app-name=Muviss", "--", title, escapeMarkup(message)))

            DesktopOs.WINDOWS -> runner.run(
                listOf(
                    "${environment["SystemRoot"] ?: "C:\\Windows"}\\System32\\WindowsPowerShell\\v1.0\\powershell.exe",
                    "-NoProfile",
                    "-NonInteractive",
                    "-WindowStyle",
                    "Hidden",
                    "-EncodedCommand",
                    Base64.getEncoder().encodeToString(BALLOON_SCRIPT.toByteArray(Charsets.UTF_16LE)),
                ),
                mapOf("MUVISS_TITLE" to title, "MUVISS_MESSAGE" to message),
            )
        }
    }

    private fun escapeMarkup(text: String) = text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

    internal companion object {
        /** A tray balloon, which needs no registered application id. The icon has to stay alive while it shows. */
        val BALLOON_SCRIPT = """
            Add-Type -AssemblyName System.Windows.Forms
            Add-Type -AssemblyName System.Drawing
            ${'$'}icon = New-Object System.Windows.Forms.NotifyIcon
            ${'$'}icon.Icon = [System.Drawing.SystemIcons]::Information
            ${'$'}icon.Visible = ${'$'}true
            ${'$'}icon.ShowBalloonTip(10000, ${'$'}env:MUVISS_TITLE, ${'$'}env:MUVISS_MESSAGE, 'Info')
            Start-Sleep -Seconds 10
            ${'$'}icon.Dispose()
        """.trimIndent()
    }
}
