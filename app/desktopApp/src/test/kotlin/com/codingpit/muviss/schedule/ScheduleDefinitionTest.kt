package com.codingpit.muviss.schedule

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The generated launchd, systemd and Task Scheduler definitions. Nothing here runs a scheduler. */
class ScheduleDefinitionTest {

    private val home = createTempDirectory("muviss-schedule").toFile()
    private val locations = ScheduleLocations(userHome = home, appData = File(home, "data"), environment = emptyMap(), userId = 501)

    /** A path that breaks XML and systemd quoting if pasted in raw. */
    private val awkward = "/Apps/Tom & Jerry's <\"100%\">/Muviss"

    @Test
    fun `launchd agent runs the launcher once at login and every 12 hours`() {
        val definition = scheduleDefinition(DesktopOs.MAC, awkward, locations)
        val plist = definition.files.single()

        assertEquals(File(home, "Library/LaunchAgents/com.codingpit.muviss.episodecheck.plist"), plist.file)
        val document = parse(plist.content)
        val strings = document.getElementsByTagName("string").let { nodes -> (0 until nodes.length).map { nodes.item(it).textContent } }
        assertEquals(listOf(LAUNCH_AGENT_LABEL, awkward, "--refresh-once", "Background"), strings)
        assertEquals("43200", document.getElementsByTagName("integer").item(0).textContent)
        assertEquals(1, document.getElementsByTagName("true").length)
        assertEquals(
            listOf("/bin/launchctl", "bootstrap", "gui/501", plist.file.absolutePath),
            definition.register.single { it.required }.arguments,
        )
        assertEquals(listOf("/bin/launchctl", "bootout", "gui/501/$LAUNCH_AGENT_LABEL"), definition.unregister.single().arguments)
    }

    @Test
    fun `systemd units quote the launcher and repeat every 12 hours`() {
        val definition = scheduleDefinition(DesktopOs.LINUX, awkward, locations)
        val (service, timer) = definition.files

        assertEquals(File(home, ".config/systemd/user/muviss-episode-check.service"), service.file)
        assertEquals(File(home, ".config/systemd/user/muviss-episode-check.timer"), timer.file)
        assertTrue("ExecStart=\"/Apps/Tom & Jerry's <\\\"100%%\\\">/Muviss\" --refresh-once\n" in service.content.decodeToString())
        assertTrue("OnUnitActiveSec=12h\n" in timer.content.decodeToString())
        assertTrue("WantedBy=timers.target\n" in timer.content.decodeToString())
        assertTrue(definition.register.all { it.arguments.take(2) == listOf("systemctl", "--user") })
    }

    @Test
    fun `systemd units follow XDG_CONFIG_HOME`() {
        val config = File(home, "xdg")
        val definition = scheduleDefinition(DesktopOs.LINUX, "/opt/muviss/bin/Muviss", locations.copy(environment = mapOf("XDG_CONFIG_HOME" to config.path)))

        assertEquals(File(config, "systemd/user"), definition.files.first().file.parentFile)
    }

    @Test
    fun `the Windows task is UTF-16 XML that needs no administrator`() {
        val definition = scheduleDefinition(DesktopOs.WINDOWS, awkward, locations.copy(environment = mapOf("SystemRoot" to "D:\\Win")))
        val task = definition.files.single()

        assertEquals(File(home, "data/episode-check-task.xml"), task.file)
        assertTrue(task.content[0] == 0xFF.toByte() && task.content[1] == 0xFE.toByte(), "no little-endian byte order mark")
        val document = parse(task.content)
        fun text(tag: String) = document.getElementsByTagName(tag).item(0).textContent
        assertEquals(awkward, text("Command"))
        assertEquals("--refresh-once", text("Arguments"))
        assertEquals("PT12H", text("Interval"))
        assertEquals("LeastPrivilege", text("RunLevel"))
        assertEquals("true", text("StartWhenAvailable"))
        assertEquals("false", text("DisallowStartIfOnBatteries"))
        assertEquals(
            listOf("D:\\Win\\System32\\schtasks.exe", "/Create", "/TN", WINDOWS_TASK_NAME, "/XML", task.file.absolutePath, "/F"),
            definition.register.single().arguments,
        )
    }

    @Test
    fun `only a path that will still be there later is used`() {
        assertNull(stableLauncher(null, DesktopOs.LINUX))
        assertNull(stableLauncher("", DesktopOs.WINDOWS))
        assertNull(stableLauncher("/Volumes/Muviss/Muviss.app/Contents/MacOS/Muviss", DesktopOs.MAC))
        assertNull(stableLauncher("/private/var/folders/x/AppTranslocation/y/d/Muviss.app/Contents/MacOS/Muviss", DesktopOs.MAC))
        val installed = "/Applications/Muviss.app/Contents/MacOS/Muviss"
        assertEquals(installed, stableLauncher(installed, DesktopOs.MAC))
    }

    /** DTD loading off: the plist names Apple's, and a test must not fetch it. */
    private fun parse(content: ByteArray) = DocumentBuilderFactory.newInstance()
        .apply { setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false) }
        .newDocumentBuilder()
        .parse(content.inputStream())
}
