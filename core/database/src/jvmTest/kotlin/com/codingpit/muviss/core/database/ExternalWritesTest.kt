package com.codingpit.muviss.core.database

import app.cash.sqldelight.Query
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Two drivers on one file stand for the iOS app and its widget extension: a write through one is invisible to
 * the other's listeners until [notifyExternalProgressWrite] re-runs them.
 */
class ExternalWritesTest {

    @Test
    fun `another driver's tick reaches this one's listeners only once notified`() {
        val directory = createTempDirectory("muviss-external-write").toFile()
        val appDriver = createFileDriver(directory)
        val widgetDriver = createFileDriver(directory)
        val query = MuvissDatabase(appDriver).episodeProgressQueries.selectAll()
        var notifications = 0
        val listener = Query.Listener { notifications++ }
        query.addListener(listener)

        widgetDriver.execute(
            null,
            "INSERT INTO episodeProgress(episodeId, mediaId, seasonNumber, episodeNumber, seen, updatedAtEpochMs, isDirty) " +
                "VALUES ('tmdb:tv:1/1/1', 'tmdb:tv:1', 1, 1, 1, 1, 1)",
            0,
        )
        assertEquals(0, notifications)

        appDriver.notifyExternalProgressWrite()

        assertEquals(1, notifications)
        assertEquals(1, query.executeAsList().size)
        query.removeListener(listener)
        appDriver.close()
        widgetDriver.close()
    }
}
