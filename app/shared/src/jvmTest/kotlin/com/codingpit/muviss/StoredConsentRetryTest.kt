package com.codingpit.muviss

import com.codingpit.muviss.core.database.DatabaseDriverFactory
import com.codingpit.muviss.core.database.MuvissDatabase
import kotlinx.coroutines.runBlocking
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * #1936: the startup consent read gives up after one failed open and falls back to On. A stored Off must survive a
 * second process losing the migration race, so the read asks again when the database would not open.
 */
class StoredConsentRetryTest {

    private fun seededDirectory(enabled: Boolean): File {
        val directory = createTempDirectory("muviss-consent-retry").toFile()
        val driver = DatabaseDriverFactory(directory).create()
        runBlocking {
            val queries = MuvissDatabase(driver).appSettingsQueries
            queries.ensureRow()
            queries.updateCrashReportsEnabled(enabled)
        }
        driver.close()
        return directory
    }

    @Test
    fun a_stored_off_is_found_after_the_first_two_opens_fail() = runBlocking {
        val directory = seededDirectory(enabled = false)
        val factory = DatabaseDriverFactory(directory)
        var opens = 0
        val consent = MuvissCrashReporting.storedConsent(
            open = {
                opens++
                if (opens < 3) error("database is locked") else factory.create()
            },
            pause = {},
        )

        assertFalse(consent, "the stored opt-out must be honoured, not replaced by the default")
        assertEquals(3, opens)
    }

    @Test
    fun a_database_that_never_opens_falls_back_to_the_default_after_three_tries() = runBlocking {
        var opens = 0
        val consent = MuvissCrashReporting.storedConsent(
            open = {
                opens++
                error("unreadable")
            },
            pause = {},
        )

        assertTrue(consent, "an unreadable database keeps the documented default (on)")
        assertEquals(3, opens)
    }

    @Test
    fun a_database_with_no_settings_row_is_a_real_answer_and_is_not_retried() = runBlocking {
        val directory = createTempDirectory("muviss-consent-empty").toFile()
        val factory = DatabaseDriverFactory(directory)
        var opens = 0
        val consent = MuvissCrashReporting.storedConsent(
            open = {
                opens++
                factory.create()
            },
            pause = {},
        )

        assertTrue(consent)
        assertEquals(1, opens, "an open that succeeded is not retried")
    }
}
