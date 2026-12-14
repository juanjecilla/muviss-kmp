package com.codingpit.muviss.feature.settings.domain

/**
 * Settings > Delete all data (EPIC 29, #72): the reset that used to need an
 * uninstall. Everything the person made goes — library, ticks, rewatches,
 * lists, triage, snoozes, profile — along with every setting and every cache,
 * so the app afterwards is a fresh install's.
 *
 * It is local, and a signed-in sync account is signed out first (#645): the
 * session ends before anything is erased, and both wait for any sync cycle already in flight,
 * so no sync can pull the library back.
 * The server copy is untouched; signing in again is a first sync and brings
 * it back. Sync is off in release builds (ADR 0018).
 */
interface LocalDataEraser {
    suspend fun deleteAllData()

    /**
     * The erase that follows a server-confirmed account deletion (#1442). The backend has already ended the
     * deleted account's session if it was still the stored one, so this does not sign out, and it does not
     * clear the session row: a session another account signed in with since the confirmation stays.
     */
    suspend fun eraseAfterAccountDeletion()
}

class DeleteAllDataUseCase(private val eraser: LocalDataEraser) {
    suspend operator fun invoke() = eraser.deleteAllData()

    /** See [LocalDataEraser.eraseAfterAccountDeletion]. */
    suspend fun afterAccountDeletion() = eraser.eraseAfterAccountDeletion()
}
