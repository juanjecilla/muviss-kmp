package com.codingpit.muviss.core.common.erase

/**
 * The copies of the library an export left inside the app's own storage. They
 * hold everything Delete all data promises to remove, so the eraser clears them.
 *
 * Android and iOS bind a real one from their host: their export is a file another
 * app reads after the share sheet closes, so it cannot be deleted when it is shared.
 */
interface ExportedFiles {
    /** Deletes every copy. Throws when one could not be deleted. */
    suspend fun clear()

    /** For the platforms that keep no copy here. */
    object None : ExportedFiles {
        override suspend fun clear() = Unit
    }
}
