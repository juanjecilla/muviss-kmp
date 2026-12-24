@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.codingpit.muviss.core.common.erase

import kotlinx.coroutines.test.runTest
import platform.Foundation.NSFileManager
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSUUID
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The file behind the iOS share sheet (#1693), over a directory of its own. */
class IosExportedFilesTest {

    private val manager = NSFileManager.defaultManager
    private val temp = NSTemporaryDirectory() + NSUUID().UUIDString
    private val fence = DataEraseFence()
    private val files = IosExportedFiles(temp)

    @BeforeTest
    fun setUp() {
        manager.createDirectoryAtPath(temp, withIntermediateDirectories = true, attributes = null, error = null)
    }

    @AfterTest
    fun tearDown() {
        manager.removeItemAtPath(temp, error = null)
    }

    @Test
    fun a_new_export_replaces_the_last_one() = runTest {
        val first = assertNotNull(files.write(export("one"), "monday.json"))
        val second = assertNotNull(files.write(export("two"), "tuesday.json"))

        assertFalse(exists(first))
        assertTrue(exists(second))
    }

    @Test
    fun clearing_removes_the_export_and_the_copies_older_versions_left() = runTest {
        files.clear() // Nothing exported yet: not a failure.
        val export = assertNotNull(files.write(export("one"), "monday.json"))
        val legacy = listOf("$temp/muviss-export.json", "$temp/muviss-backup-2026-10-07.json")
        val other = "$temp/poster.json"
        (legacy + other).forEach { manager.createFileAtPath(it, contents = null, attributes = null) }

        files.clear()

        assertFalse(exists(export))
        assertEquals(emptyList(), legacy.filter(::exists))
        assertTrue(exists(other))
    }

    @Test
    fun clearing_fails_when_the_temporary_directory_cannot_be_listed() = runTest {
        // A directory that does not exist cannot be listed; that is a failure, not "no legacy copies".
        val unlistable = IosExportedFiles("$temp/missing")

        assertFails { unlistable.clear() }
    }

    @Test
    fun an_export_read_before_delete_all_data_writes_no_file_after_it() = runTest {
        val export = export("the deleted library")
        fence.erase { }

        assertNull(files.write(export, "backup.json"))
    }

    private suspend fun export(json: String) = fence.guardedFetch { json }

    private fun exists(path: String) = manager.fileExistsAtPath(path)
}
