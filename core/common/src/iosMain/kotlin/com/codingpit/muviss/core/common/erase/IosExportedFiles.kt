@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class)

package com.codingpit.muviss.core.common.erase

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.withContext
import platform.Foundation.NSFileManager
import platform.Foundation.NSString
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSUTF8StringEncoding
import platform.Foundation.writeToFile

/**
 * The one export file iOS keeps, in its own directory under [temporaryDirectory].
 *
 * A new export replaces the last one, so at most one copy exists. The file is not deleted after
 * sharing: the receiving app may read it later, and iOS empties the temp directory only when it
 * needs space, so [clear] is what keeps Delete all data's promise (#1693).
 */
class IosExportedFiles(
    temporaryDirectory: String = NSTemporaryDirectory(),
    private val io: CoroutineDispatcher = Dispatchers.IO,
) : ExportedFiles {
    private val manager = NSFileManager.defaultManager
    private val root = temporaryDirectory.trimEnd('/')
    private val directory = "$root/$DIRECTORY"

    /** The path of the written file, or null when Delete all data ran after [export] was requested. */
    suspend fun write(export: DataEraseFence.Guarded<String>, fileName: String): String? {
        var path: String? = null
        export.write {
            withContext(io) {
                remove(directory)
                val created = manager.createDirectoryAtPath(directory, withIntermediateDirectories = true, attributes = null, error = null)
                check(created) { "Could not create the export directory" }
                val file = "$directory/$fileName"

                @Suppress("CAST_NEVER_SUCCEEDS")
                val written = (export.value as NSString).writeToFile(file, atomically = true, encoding = NSUTF8StringEncoding, error = null)
                check(written) { "Could not write the export file" }
                path = file
            }
        }
        return path
    }

    override suspend fun clear() = withContext(io) {
        remove(directory)
        // Older versions wrote straight into the temp directory, under these two names. A listing that
        // fails is not an empty one: a legacy copy may be there, so it is an error, not a clean result.
        val names = manager.contentsOfDirectoryAtPath(root, error = null)
            ?: error("Could not list the temporary directory")
        names.filterIsInstance<String>()
            .filter(LEGACY_NAME::matches)
            .forEach { remove("$root/$it") }
    }

    private fun remove(path: String) {
        if (manager.fileExistsAtPath(path)) check(manager.removeItemAtPath(path, error = null)) { "Could not delete the last export" }
    }

    private companion object {
        const val DIRECTORY = "exports"
        val LEGACY_NAME = Regex("""muviss-(export|backup-\d{4}-\d{2}-\d{2})\.json""")
    }
}
