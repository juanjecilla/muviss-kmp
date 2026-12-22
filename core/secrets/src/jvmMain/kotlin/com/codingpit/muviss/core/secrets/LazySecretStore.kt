package com.codingpit.muviss.core.secrets

import com.codingpit.muviss.core.common.secrets.SecretStore

/**
 * A [SecretStore] that builds its vault only when there is something to read or change. Building KSafe tests the OS
 * key store by writing, reading and deleting an item, and every launch asks for the Own TMDB Key, which most people
 * do not have (#1804). [isStored] answers that without the vault.
 *
 * Once built, the vault answers everything: the file [isStored] reads can be behind a write just made. Clearing always
 * builds it, so Delete all data also removes what the file does not show.
 */
internal class LazySecretStore(private val isStored: (String) -> Boolean, build: () -> SecretStore) : SecretStore {
    private val vault = lazy(build)

    override suspend fun get(name: String): String? = if (vault.isInitialized() || isStored(name)) vault.value.get(name) else null

    override suspend fun put(name: String, value: String) = vault.value.put(name, value)

    override suspend fun clear(name: String) = vault.value.clear(name)

    override suspend fun clearAll() = vault.value.clearAll()
}
