package com.codingpit.muviss.schedule

import java.io.File
import java.io.RandomAccessFile
import java.nio.channels.OverlappingFileLockException

/**
 * Keeps the scheduled check out while a window is open, which runs its own checks. Windows share the lock; the
 * check takes it alone. The OS drops it when a process ends, however it ends.
 */
class InstanceLock(private val file: File) {

    /** Blocks while a check is running, so call it off the main thread. */
    fun holdForWindow(): AutoCloseable = open().also { it.channel.lock(0, Long.MAX_VALUE, true) }

    /** Null when a window, or another check, already holds it. */
    fun tryHoldForCheck(): AutoCloseable? {
        val handle = open()
        val lock = try {
            handle.channel.tryLock()
        } catch (_: OverlappingFileLockException) {
            // Held elsewhere in this same JVM, which only a test does.
            null
        }
        if (lock == null) handle.close()
        return lock?.let { handle }
    }

    private fun open(): RandomAccessFile {
        file.parentFile?.mkdirs()
        return RandomAccessFile(file, "rw")
    }
}
