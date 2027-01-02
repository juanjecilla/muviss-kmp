package com.codingpit.muviss.feature.settings.data

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** #2008: a settings choice is dropped only when Delete all data deleted the row it was made for. */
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
            offRan = writes.write(requestedAt) { value = false }
        }
        writes.erase { }
        assertTrue(writes.write(writes.request()) { value = true })
        gate.complete(Unit)
        off.join()

        assertEquals(false, offRan)
        assertTrue(value)
    }

    @Test
    fun `an Off delayed past an erase that deleted the rows and then failed does not undo a newer On`() = runTest {
        val writes = DeviceBackupWrites()
        var value = false
        val gate = CompletableDeferred<Unit>()
        var offRan: Boolean? = null

        val requestedAt = writes.request()
        val off = launch(start = CoroutineStart.UNDISPATCHED) {
            gate.await()
            offRan = writes.write(requestedAt) { value = false }
        }
        runCatching {
            writes.erase {
                writes.rowsDeleted()
                error("keychain locked")
            }
        }
        assertTrue(writes.write(writes.request()) { value = true })
        gate.complete(Unit)
        off.join()

        assertEquals(false, offRan)
        assertTrue(value)
    }

    @Test
    fun `an On made before an erase that deleted the rows and then failed is dropped`() = runTest {
        val writes = DeviceBackupWrites()
        val requestedAt = writes.request()

        runCatching {
            writes.erase {
                writes.rowsDeleted()
                error("keychain locked")
            }
        }

        assertFalse(writes.write(requestedAt) { error("a choice for the deleted row must not run") })
    }

    @Test
    fun `an Off delayed past a failed erase that kept the rows is still written`() = runTest {
        val writes = DeviceBackupWrites()
        var value = true
        val requestedAt = writes.request()

        runCatching { writes.erase { error("disk full") } }

        assertTrue(writes.write(requestedAt) { value = false })
        assertFalse(value)
    }

    /** The round-9 finding: an On made while an erase runs is not lost when that erase fails before deleting the row. */
    @Test
    fun `an On made during an erase that failed before deleting the rows is applied after it`() = runTest {
        val writes = DeviceBackupWrites()
        var value = false
        var onRan: Boolean? = null

        runCatching {
            writes.erase {
                val requestedAt = writes.request()
                launch(start = CoroutineStart.UNDISPATCHED) { onRan = writes.write(requestedAt) { value = true } }
                error("disk full")
            }
        }
        testScheduler.advanceUntilIdle()

        assertEquals(true, onRan)
        assertTrue(value)
    }

    /** Round 8: an On made while an erase runs is dropped when that erase deletes the rows, even after it. */
    @Test
    fun `an On made during an erase that deleted the rows is dropped`() = runTest {
        val writes = DeviceBackupWrites()
        var onRan: Boolean? = null

        writes.erase {
            writes.rowsDeleted()
            val requestedAt = writes.request()
            launch(start = CoroutineStart.UNDISPATCHED) { onRan = writes.write(requestedAt) { error("must not run") } }
        }
        testScheduler.advanceUntilIdle()

        assertEquals(false, onRan)
    }
}
