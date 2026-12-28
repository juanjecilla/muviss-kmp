package com.codingpit.muviss.core.common.erase

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.UUID

/**
 * The one export Android keeps, in its own directory under [cacheDir]. The
 * directory is the only path the app's `FileProvider` can serve
 * (`res/xml/export_paths.xml` names it too, and the two must stay equal).
 *
 * A new export replaces the last one, so at most one copy exists. The file is
 * not deleted after sharing: the receiving app may read it at any later moment.
 * Each export gets its own subdirectory, so the content URI a recipient was
 * granted never resolves to a later export, even when the file name repeats.
 */
class AndroidExportedFiles(cacheDir: File, private val io: CoroutineDispatcher = Dispatchers.IO) : ExportedFiles {
    private val directory = File(cacheDir, DIRECTORY)

    /** The written file, or null when Delete all data ran after [export] was requested. */
    suspend fun write(export: DataEraseFence.Guarded<String>, fileName: String): File? {
        var file: File? = null
        export.write {
            withContext(io) {
                deleteAll()
                val own = File(directory, UUID.randomUUID().toString())
                if (!own.isDirectory && !own.mkdirs()) throw IOException("Could not create the export directory")
                file = File(own, fileName).apply { writeText(export.value) }
            }
        }
        return file
    }

    override suspend fun clear() = withContext(io) { deleteAll() }

    private fun deleteAll() {
        if (!directory.deleteRecursively()) throw IOException("Could not delete the last export")
    }

    companion object {
        const val DIRECTORY = "exports"
    }
}
