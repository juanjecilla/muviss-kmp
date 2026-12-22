package com.codingpit.muviss.schedule

import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class InstanceLockTest {

    private val lock = InstanceLock(File(createTempDirectory("muviss-lock").toFile(), "instance.lock"))

    @Test
    fun `the check stays out while a window holds the lock`() {
        val window = lock.holdForWindow()
        assertNull(lock.tryHoldForCheck())

        window.close()
        assertNotNull(lock.tryHoldForCheck()).close()
    }

    @Test
    fun `two checks do not run together`() {
        val first = assertNotNull(lock.tryHoldForCheck())

        assertNull(lock.tryHoldForCheck())
        first.close()
    }
}
