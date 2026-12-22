package com.codingpit.muviss.notifications

import com.codingpit.muviss.schedule.CommandRunner
import com.codingpit.muviss.schedule.DesktopOs

/**
 * Posts a notification from a process with no tray icon (ADR 0042). Titles come from TMDB, so they only ever
 * travel as arguments, never inside script source. Windows has no scheduled check, so nothing to post from.
 */
class SystemNotifier(private val os: DesktopOs, private val runner: CommandRunner) {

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

            DesktopOs.WINDOWS -> false
        }
    }

    private fun escapeMarkup(text: String) = text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
}
