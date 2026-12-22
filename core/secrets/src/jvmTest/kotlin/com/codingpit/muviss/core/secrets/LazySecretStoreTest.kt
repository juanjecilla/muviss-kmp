package com.codingpit.muviss.core.secrets

import com.codingpit.muviss.core.common.secrets.InMemorySecretStore
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

/** Over an in-memory vault: building the real one would write to the machine's key store. */
class LazySecretStoreTest {

    private var built = 0
    private val vault = InMemorySecretStore()
    private val stored = mutableSetOf<String>()
    private val store = LazySecretStore(isStored = { it in stored }) {
        built++
        vault
    }

    @Test
    fun `reading a secret nobody stored never builds the vault`() = runTest {
        assertNull(store.get(NAME))
        assertNull(store.get(NAME))

        assertEquals(0, built)
    }

    @Test
    fun `a stored secret is read from the vault, built once`() = runTest {
        vault.put(NAME, "key")
        stored += NAME

        assertEquals("key", store.get(NAME))
        assertEquals("key", store.get(NAME))
        assertEquals(1, built)
    }

    @Test
    fun `a secret just saved is read back before the file shows it`() = runTest {
        store.put(NAME, "key")

        assertEquals("key", store.get(NAME))
    }

    @Test
    fun `clearing always reaches the vault`() = runTest {
        vault.put(NAME, "key")
        store.clear(NAME)
        assertNull(vault.get(NAME))

        vault.put(NAME, "key")
        store.clearAll()
        assertNull(vault.get(NAME))
    }

    @Test
    fun `the desktop store is the lazy one`() {
        assertIs<LazySecretStore>(createPlatformSecretStore())
    }

    private companion object {
        const val NAME = "tmdb.ownKey"
    }
}
