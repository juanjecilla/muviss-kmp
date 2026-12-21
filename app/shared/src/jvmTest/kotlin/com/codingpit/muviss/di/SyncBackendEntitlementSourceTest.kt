@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.codingpit.muviss.di

import com.codingpit.muviss.core.sync.NoOpSyncBackend
import com.codingpit.muviss.core.sync.SyncBackend
import com.codingpit.muviss.core.sync.SyncBackendId
import com.codingpit.muviss.core.sync.SyncSession
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

class SyncBackendEntitlementSourceTest {

    private fun session(accessToken: String) = SyncSession(
        backendId = SyncBackendId.SUPABASE,
        userId = "user-1",
        email = null,
        accessToken = accessToken,
        refreshToken = "refresh",
        expiresAtEpochMs = 3_600_000L,
    )

    @Test
    fun `a new token changes the credentials marker even when its hash equals the old one's`() = runTest {
        // "Aa" and "BB" share a String.hashCode(): a marker built from the hash would not change, and
        // the provider's distinctUntilChanged would skip re-reading the entitlement for the new token.
        assertEquals("Aa".hashCode(), "BB".hashCode())
        val sessions = MutableStateFlow<SyncSession?>(session("Aa"))
        val backend = object : SyncBackend by NoOpSyncBackend() {
            override val session = sessions
        }
        val source = SyncBackendEntitlementSource(backend)

        val markers = mutableListOf<String?>()
        val collecting = launch(UnconfinedTestDispatcher(testScheduler)) { source.credentials.take(2).toList(markers) }
        sessions.value = session("BB")
        collecting.join()

        assertEquals(2, markers.size, "both tokens produce a marker")
        assertNotEquals(markers[0], markers[1], "the replacement is a change")
    }
}
