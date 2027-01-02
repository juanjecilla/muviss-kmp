package com.codingpit.muviss.export

import com.codingpit.muviss.core.common.erase.AndroidExportedFiles
import com.codingpit.muviss.core.common.erase.DataEraseFence
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The file behind the share sheet (#1547), over a plain directory. */
class AndroidExportedFilesTest {

    @get:Rule
    val cache = TemporaryFolder()

    private val fence = DataEraseFence()

    private val exports get() = File(cache.root, AndroidExportedFiles.DIRECTORY)

    @Test
    fun `an export larger than a Binder buffer is written whole`() = runTest {
        val json = "\"é\",".repeat(1_500_000)

        val file = AndroidExportedFiles(cache.root).write(export(json), "backup.json")!!

        assertEquals(exports, file.parentFile.parentFile)
        assertEquals(json, file.readText())
    }

    @Test
    fun `a new export replaces the last one`() = runTest {
        val files = AndroidExportedFiles(cache.root)
        files.write(export("one"), "monday.json")
        files.write(export("two"), "tuesday.json")

        val subdirectories = exports.listFiles().orEmpty()
        assertEquals(1, subdirectories.size)
        assertEquals(listOf("tuesday.json"), subdirectories.single().list()?.toList())
    }

    @Test
    fun `an export under the same file name gets a new path, so an earlier grant no longer resolves`() = runTest {
        val files = AndroidExportedFiles(cache.root)
        val first = files.write(export("for recipient A"), "backup.json")!!
        val second = files.write(export("for recipient B"), "backup.json")!!

        assertTrue(first.absolutePath != second.absolutePath)
        assertTrue(!first.exists())
        assertEquals("for recipient B", second.readText())
    }

    @Test
    fun `clearing removes the export and leaves the rest of the cache alone`() = runTest {
        val images = cache.newFile("poster.jpg")
        val files = AndroidExportedFiles(cache.root)
        files.clear() // Nothing exported yet: not a failure.
        files.write(export("one"), "monday.json")

        files.clear()

        assertTrue(exports.list().isNullOrEmpty())
        assertTrue(images.exists())
    }

    @Test
    fun `an export read before Delete all data writes no file after it`() = runTest {
        val export = export("the deleted library")
        fence.erase { }

        assertNull(AndroidExportedFiles(cache.root).write(export, "backup.json"))
        assertTrue(exports.list().isNullOrEmpty())
    }

    private suspend fun export(json: String) = fence.guardedFetch { json }

    @Test
    fun `a directory that cannot be created is a failure, not a silent nothing`() = runTest {
        val notADirectory = cache.newFile("file")

        assertFailsWith<IOException> { AndroidExportedFiles(notADirectory).write(export("one"), "monday.json") }
    }
}
