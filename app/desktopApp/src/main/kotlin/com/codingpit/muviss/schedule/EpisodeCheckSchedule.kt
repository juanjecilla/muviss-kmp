package com.codingpit.muviss.schedule

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

/**
 * The OS schedule for the check that runs while Muviss is closed. Whether it is installed is read from the
 * definition files, so there is no second stored flag to disagree with them.
 */
class EpisodeCheckSchedule(private val definition: ScheduleDefinition, private val runner: CommandRunner) {

    val isInstalled: Boolean get() = definition.files.any { it.file.exists() }

    /** Writes the definition and registers it. A registration the OS refuses leaves nothing behind. */
    fun install(): Boolean {
        write()
        val registered = register()
        if (!registered) remove()
        return registered
    }

    /**
     * Rewrites an existing schedule that no longer matches (the app moved, say). Never creates one. A refused
     * registration puts the old files back, so the next launch sees them as stale and tries again.
     */
    fun repair() {
        if (!isInstalled) return
        val current = definition.files.all { it.file.exists() && it.file.readBytes().contentEquals(it.content) }
        if (current) return
        val previous = definition.files.map { it.file to it.file.takeIf(File::exists)?.readBytes() }
        write()
        if (!register()) previous.forEach { (file, bytes) -> if (bytes == null) file.delete() else file.writeBytes(bytes) }
    }

    fun remove() {
        if (!isInstalled) return
        definition.unregister.forEach { runner.run(it.arguments) }
        definition.files.forEach { it.file.delete() }
        definition.afterRemoval.forEach { runner.run(it.arguments) }
    }

    private fun write() {
        definition.files.forEach {
            it.file.parentFile?.mkdirs()
            it.file.writeBytes(it.content)
        }
    }

    private fun register(): Boolean = definition.register.all { runner.run(it.arguments) || !it.required }
}

/**
 * Keeps [schedule] in step with the notifications setting while the window is open.
 *
 * It registers **only when the setting goes from off to on** in front of us. The first value, the one found at
 * startup, can only repair or remove: the setting predates the schedule, and on an install old enough its "on" was
 * a column default nobody chose.
 */
suspend fun followNotificationsSetting(
    enabled: Flow<Boolean>,
    schedule: EpisodeCheckSchedule,
    dispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    var previous: Boolean? = null
    enabled.distinctUntilChanged().collect { on ->
        val before = previous
        previous = on
        withContext(dispatcher) {
            try {
                when {
                    !on -> schedule.remove()
                    before == null -> schedule.repair()
                    else -> schedule.install()
                }
            } catch (_: IOException) {
                // A read-only or full home directory must not end the collection: turning it off still has to work.
            }
        }
    }
}

/**
 * The launcher a schedule can point at, or null when there is none to rely on: an unpackaged run (`./gradlew
 * run`) has no `jpackage.app-path`, and a macOS app opened from its disk image or quarantined by Gatekeeper runs
 * from a path that will not be there later.
 */
fun stableLauncher(appPath: String?, os: DesktopOs): String? = appPath?.takeIf { path ->
    path.isNotBlank() && !(os == DesktopOs.MAC && (path.startsWith("/Volumes/") || "/AppTranslocation/" in path))
}
