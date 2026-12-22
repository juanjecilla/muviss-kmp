package com.codingpit.muviss.core.sync

/**
 * Local work a feature must finish before a sync cycle reads or pushes what it owns (#812).
 *
 * The cycle merges a dirty singleton with the account's copy before it pushes, so a feature whose local state is
 * only converted on its own first read (the Muted Genres legacy string, ADR 0036) would otherwise lose that state
 * to a pulled copy that makes the conversion a no-op. `:core:sync` cannot see the feature's codec, so the feature
 * binds one of these and the engine runs it first. Runs once per cycle, after the account check, and must be
 * idempotent.
 */
fun interface SyncPreparation {
    suspend fun prepare()
}
