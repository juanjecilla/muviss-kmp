package com.codingpit.muviss.backup

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import java.io.File

/**
 * What a phone restored from Device Backup must choose again rather than inherit (ADR 0034, #1977, #2011).
 *
 * The backup carries the whole library database, `appSettings` included, so a restored phone would otherwise start
 * with the source phone's settings. Most of them only shape what the person sees. "Include in assistant list"
 * (`specialsLeftInAssistant`, #1459) is different: it lets apps Android authorizes on *this* phone read more of the
 * library through AppFunctions, so it is turned off after a restore and has to be turned on there.
 *
 * The reset fails closed. The backup agent writes [marker] (in `noBackupFilesDir`, which no backup ever carries)
 * before it runs [RESET_SQL] and removes it only once the update has committed. While the marker is there the
 * assistant treats the switch as off ([gate]), and every app start retries the reset ([finishPending]).
 */
internal class RestoredChoices(private val marker: File) {

    /** Whether a restore's reset has not been confirmed yet. */
    fun pending(): Boolean = marker.exists()

    /** Records that a reset is owed. Called before the reset is tried, so a failed one is never forgotten. */
    fun markPending() {
        runCatching {
            marker.parentFile?.mkdirs()
            marker.createNewFile()
        }
    }

    /** Called once the reset has committed. */
    fun clear() {
        marker.delete()
    }

    /** The switch as the assistant may use it: off while a restore's reset is still owed, whatever the row says. */
    fun gate(choice: Flow<Boolean>): Flow<Boolean> = choice.map { it && !pending() }

    /** Retries an owed reset with [reset], and clears the marker once it returns. A failure keeps it for next time. */
    suspend fun finishPending(reset: suspend () -> Unit) {
        if (!pending()) return
        runCatching { reset() }.onSuccess { clear() }
    }

    companion object {
        /**
         * Run against the restored database before the app opens it. A missing row changes nothing. On a database from
         * before the column existed it fails; the migration that adds the column gives it its default, off, and the
         * app's retry then confirms it.
         */
        const val RESET_SQL = "UPDATE appSettings SET specialsLeftInAssistant = 0 WHERE id = 0"

        /** The marker's name inside `noBackupFilesDir`. */
        const val MARKER_NAME = "restore-reset-pending"

        fun inDirectory(noBackupDir: File) = RestoredChoices(File(noBackupDir, MARKER_NAME))
    }
}
