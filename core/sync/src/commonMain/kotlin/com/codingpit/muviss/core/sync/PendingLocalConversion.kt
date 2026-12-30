package com.codingpit.muviss.core.sync

/**
 * Converts local data that predates sync into its synced form before a cycle reads anything from the account
 * (ADR 0036, #644). Today that is the legacy `appSettings.mutedGenres` string: its one-time conversion runs only
 * while the device has no Muted Genres marker, so a marker pulled from the account first would make the device
 * believe the person had already chosen and drop the list made before sync existed.
 *
 * `:core:sync` cannot name the settings feature (ADR 0004), so this is a seam, the same indirection as
 * [AccountLocalDataEraser]: `:app:shared` binds the settings repository's conversion over the no-op default.
 * It must be idempotent: [SyncEngine] calls it on every cycle, and a failure fails the cycle rather than letting
 * a pull run over a list that was never converted.
 */
fun interface PendingLocalConversion {
    suspend fun convert()
}

/** The default binding `:core:sync` ships on its own, and every test that has no legacy data to convert. */
object NoOpPendingLocalConversion : PendingLocalConversion {
    override suspend fun convert() = Unit
}
