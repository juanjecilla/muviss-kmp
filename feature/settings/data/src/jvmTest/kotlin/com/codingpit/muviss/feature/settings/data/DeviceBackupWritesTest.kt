package com.codingpit.muviss.feature.settings.data

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** #2008: how an Off is ordered against Delete all data and against a newer On. */
class DeviceBackupWritesTest {

    @Test
    fun `an Off delayed past a completed erase does not undo an On made for the next library`() = runTest {
        val writes = DeviceBackupWrites()
        var value = false
        val gate = CompletableDeferred<Unit>()
        var offRan: Boolean? = null

        // The Off is chosen, then held up before it reaches the lock.
        val requestedAt = writes.request()
        val off = launch(start = CoroutineStart.UNDISPATCHED) {
            gate.await()
            offRan = writes.revoke(requestedAt) { value = false }
        }
        writes.erase { }
        assertTrue(writes.write(writes.request()) { value = true })
        gate.complete(Unit)
        off.join()

        assertEquals(false, offRan)
        assertTrue(value)
    }

    @Test
    fun `an Off delayed past a failed erase is still written`() = runTest {
        val writes = DeviceBackupWrites()
        var value = true
        val requestedAt = writes.request()

        runCatching { writes.erase { error("disk full") } }

        assertTrue(writes.revoke(requestedAt) { value = false })
        assertFalse(value)
    }
}
