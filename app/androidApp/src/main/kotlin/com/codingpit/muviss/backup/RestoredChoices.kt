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
 * It fails closed by construction. The assistant may use the stored value only once *this install* has confirmed
 * it: [token] sits in `noBackupFilesDir`, which no backup or transfer ever carries, so a restored phone never has it.
 * Each app start that finds it missing turns the switch off in the database and only then writes it ([confirm]).
 * Until then, or if every write fails, the assistant sees the switch as off ([gate]). The backup agent also deletes
 * the token and resets the column as the restore finishes ([invalidate], [RESET_SQL]), for a restore onto a phone
 * that already had the app.
 */
internal class RestoredChoices(private val token: File) {

    /** Whether this install has turned the switch off since it last received a restored database. */
    fun confirmed(): Boolean = token.exists()

    /** Called by the backup agent as a restore finishes: the restored value is not this install's choice. */
    fun invalidate() {
        runCatching { token.delete() }
    }

    /** The switch as the assistant may use it: off until this install has confirmed it, whatever the row says. */
    fun gate(choice: Flow<Boolean>): Flow<Boolean> = choice.map { it && confirmed() }

    /**
     * Turns the switch off with [reset] and then records the confirmation, unless it is already recorded. A failure
     * of either leaves it unconfirmed, so the assistant keeps the switch off and the next start tries again.
     */
    suspend fun confirm(reset: suspend () -> Unit) {
        if (confirmed()) return
        runCatching {
            reset()
            token.parentFile?.mkdirs()
            token.createNewFile()
        }
    }

    companion object {
        /**
         * Turns the switch off without creating the settings row: a fresh install has none, and the row's own default
         * is off. Used by the agent against the restored file and by [confirm] at app start.
         */
        const val RESET_SQL = "UPDATE appSettings SET specialsLeftInAssistant = 0 WHERE id = 0"

        /** The confirmation's name inside `noBackupFilesDir`. */
        const val TOKEN_NAME = "assistant-choice-confirmed"

        fun inDirectory(noBackupDir: File) = RestoredChoices(File(noBackupDir, TOKEN_NAME))
    }
}
