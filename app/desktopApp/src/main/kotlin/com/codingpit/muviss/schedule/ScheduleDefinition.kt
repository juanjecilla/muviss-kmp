package com.codingpit.muviss.schedule

import java.io.File

/** The argument that makes the app run one episode check and exit, with no window. */
const val REFRESH_ONCE_ARGUMENT = "--refresh-once"

/** What one OS needs on disk, and the commands that tell its scheduler about it (ADR 0042). */
data class ScheduleDefinition(
    val files: List<DefinitionFile>,
    val register: List<ScheduleCommand>,
    val unregister: List<ScheduleCommand>,
    /** Run once the files are gone. */
    val afterRemoval: List<ScheduleCommand> = emptyList(),
)

class DefinitionFile(val file: File, val content: ByteArray)

/** [required] commands decide whether registration worked. */
data class ScheduleCommand(val arguments: List<String>, val required: Boolean = true)

/** Where the definitions go; every root is passed in so a test can use a temp directory. */
data class ScheduleLocations(
    val userHome: File,
    val appData: File,
    val environment: Map<String, String>,
    /** macOS only: `launchctl` addresses a user's agents by numeric id. */
    val userId: Int,
)

const val LAUNCH_AGENT_LABEL = "com.codingpit.muviss.episodecheck"
const val SYSTEMD_UNIT = "muviss-episode-check"
const val WINDOWS_TASK_NAME = "Muviss episode check"
private const val INTERVAL_HOURS = 12
private val UTF_16LE_BOM = byteArrayOf(0xFF.toByte(), 0xFE.toByte())

fun scheduleDefinition(os: DesktopOs, launcher: String, locations: ScheduleLocations): ScheduleDefinition = when (os) {
    DesktopOs.MAC -> launchAgent(launcher, locations)
    DesktopOs.WINDOWS -> scheduledTask(launcher, locations)
    DesktopOs.LINUX -> systemdTimer(launcher, locations)
}

private fun launchAgent(launcher: String, locations: ScheduleLocations): ScheduleDefinition {
    val plist = File(locations.userHome, "Library/LaunchAgents/$LAUNCH_AGENT_LABEL.plist")
    // RunAtLoad runs it at each login too: StartInterval alone restarts its count there, so a Mac that is
    // never logged in for 12 hours at a stretch would never check.
    val content = """
        <?xml version="1.0" encoding="UTF-8"?>
        <!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
        <plist version="1.0">
        <dict>
            <key>Label</key>
            <string>$LAUNCH_AGENT_LABEL</string>
            <key>ProgramArguments</key>
            <array>
                <string>${xml(launcher)}</string>
                <string>$REFRESH_ONCE_ARGUMENT</string>
            </array>
            <key>StartInterval</key>
            <integer>${INTERVAL_HOURS * 60 * 60}</integer>
            <key>RunAtLoad</key>
            <true/>
            <key>ProcessType</key>
            <string>Background</string>
        </dict>
        </plist>
    """.trimIndent() + "\n"
    val domain = "gui/${locations.userId}"
    val bootout = ScheduleCommand(listOf("/bin/launchctl", "bootout", "$domain/$LAUNCH_AGENT_LABEL"), required = false)
    return ScheduleDefinition(
        files = listOf(DefinitionFile(plist, content.encodeToByteArray())),
        // Out first: bootstrap refuses a label that is already loaded, which is the case when repairing.
        register = listOf(bootout, ScheduleCommand(listOf("/bin/launchctl", "bootstrap", domain, plist.absolutePath))),
        unregister = listOf(bootout),
    )
}

private fun systemdTimer(launcher: String, locations: ScheduleLocations): ScheduleDefinition {
    val config = locations.environment["XDG_CONFIG_HOME"]?.takeIf { it.isNotBlank() }?.let(::File)
        ?: File(locations.userHome, ".config")
    val units = File(config, "systemd/user")
    val service = """
        [Unit]
        Description=Muviss new episode check

        [Service]
        Type=oneshot
        ExecStart=${systemdQuote(launcher)} $REFRESH_ONCE_ARGUMENT
        TimeoutStartSec=10min
    """.trimIndent() + "\n"
    val timer = """
        [Unit]
        Description=Muviss new episode check, every $INTERVAL_HOURS hours

        [Timer]
        OnStartupSec=5min
        OnUnitActiveSec=${INTERVAL_HOURS}h

        [Install]
        WantedBy=timers.target
    """.trimIndent() + "\n"
    val systemctl = listOf("systemctl", "--user")
    val reload = ScheduleCommand(systemctl + "daemon-reload")
    val timerName = "$SYSTEMD_UNIT.timer"
    return ScheduleDefinition(
        files = listOf(
            DefinitionFile(File(units, "$SYSTEMD_UNIT.service"), service.encodeToByteArray()),
            DefinitionFile(File(units, timerName), timer.encodeToByteArray()),
        ),
        register = listOf(
            reload,
            ScheduleCommand(systemctl + listOf("enable", timerName)),
            // Restart, not start: a repair has to pick up the new definition.
            ScheduleCommand(systemctl + listOf("restart", timerName)),
        ),
        unregister = listOf(ScheduleCommand(systemctl + listOf("disable", "--now", timerName), required = false)),
        afterRemoval = listOf(reload.copy(required = false)),
    )
}

private fun scheduledTask(launcher: String, locations: ScheduleLocations): ScheduleDefinition {
    // Task Scheduler keeps its own copy; this one is what we compare against and read "installed" from.
    val file = File(locations.appData, "episode-check-task.xml")
    // A TimeTrigger in the past with a repetition: a logon trigger would need administrator rights.
    val content = """
        <?xml version="1.0" encoding="UTF-16"?>
        <Task version="1.2" xmlns="http://schemas.microsoft.com/windows/2004/02/mit/task">
          <RegistrationInfo>
            <Description>Muviss new episode check</Description>
          </RegistrationInfo>
          <Triggers>
            <TimeTrigger>
              <Repetition>
                <Interval>PT${INTERVAL_HOURS}H</Interval>
                <StopAtDurationEnd>false</StopAtDurationEnd>
              </Repetition>
              <StartBoundary>2020-01-01T09:00:00</StartBoundary>
              <Enabled>true</Enabled>
            </TimeTrigger>
          </Triggers>
          <Principals>
            <Principal id="Author">
              <LogonType>InteractiveToken</LogonType>
              <RunLevel>LeastPrivilege</RunLevel>
            </Principal>
          </Principals>
          <Settings>
            <MultipleInstancesPolicy>IgnoreNew</MultipleInstancesPolicy>
            <DisallowStartIfOnBatteries>false</DisallowStartIfOnBatteries>
            <StopIfGoingOnBatteries>false</StopIfGoingOnBatteries>
            <StartWhenAvailable>true</StartWhenAvailable>
            <RunOnlyIfNetworkAvailable>true</RunOnlyIfNetworkAvailable>
            <Enabled>true</Enabled>
            <ExecutionTimeLimit>PT10M</ExecutionTimeLimit>
          </Settings>
          <Actions Context="Author">
            <Exec>
              <Command>${xml(launcher)}</Command>
              <Arguments>$REFRESH_ONCE_ARGUMENT</Arguments>
            </Exec>
          </Actions>
        </Task>
    """.trimIndent() + "\n"
    val systemRoot = locations.environment["SystemRoot"] ?: "C:\\Windows"
    val schtasks = "$systemRoot\\System32\\schtasks.exe"
    return ScheduleDefinition(
        // Little-endian with its byte order mark, as Task Scheduler exports it. `Charsets.UTF_16` writes big-endian.
        files = listOf(DefinitionFile(file, UTF_16LE_BOM + content.toByteArray(Charsets.UTF_16LE))),
        register = listOf(ScheduleCommand(listOf(schtasks, "/Create", "/TN", WINDOWS_TASK_NAME, "/XML", file.absolutePath, "/F"))),
        unregister = listOf(ScheduleCommand(listOf(schtasks, "/Delete", "/TN", WINDOWS_TASK_NAME, "/F"), required = false)),
    )
}

private fun xml(text: String): String = text
    .replace("&", "&amp;")
    .replace("<", "&lt;")
    .replace(">", "&gt;")
    .replace("\"", "&quot;")

/** One quoted word of a systemd command line; `%` starts a specifier there, so it is doubled. */
private fun systemdQuote(text: String): String = "\"" + text.replace("\\", "\\\\").replace("\"", "\\\"").replace("%", "%%") + "\""
