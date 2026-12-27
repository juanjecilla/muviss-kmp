package com.codingpit.muviss.core.common.erase

import kotlin.concurrent.Volatile

/**
 * Counts Delete all data runs in this process, moving when one **begins**.
 *
 * A reader that captures [current] before an erase and compares it after reading can tell that an erase ran in
 * between. It has to move at the start, not when the erase finishes: a switch turned on after the rows were
 * committed would otherwise pass a check that still sees the old count. The owner calls [begin] under its own lock,
 * so erases never overlap and the count is never bumped twice at once.
 *
 * Shared through Koin: the eraser's owner and every reader must see the same instance (#2008).
 */
class EraseGeneration {
    @Volatile
    private var count = 0L

    /** The number of erases begun so far. Taken before a read and compared after it. */
    fun current(): Long = count

    /** Called by the erase's owner as the erase begins. */
    fun begin() {
        count++
    }
}
