package com.codingpit.muviss.core.secrets

import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Against hand-written files in a temp home: the real KSafe would write to the machine's key store. */
class StoredSecretProbeTest {

    private val home = Files.createTempDirectory("muviss-secret-probe").toFile()
    private val directory = File(home, ".eu_anifantakis_ksafe/com.codingpit.muviss")

    @AfterTest
    fun tearDown() {
        home.deleteRecursively()
    }

    private fun write(fileName: String, content: String) {
        directory.mkdirs()
        File(directory, fileName).writeBytes(byteArrayOf(0x0a, -1, 0) + content.encodeToByteArray())
    }

    private fun stored() = desktopSecretStored("tmdb.ownKey", home)

    @Test
    fun `no store file means nothing stored`() {
        assertFalse(stored())
    }

    @Test
    fun `a store without the entry holds nothing`() {
        write("eu_anifantakis_ksafe_datastore_secrets.preferences_pb", "__ksafe_value_other")

        assertFalse(stored())
    }

    @Test
    fun `the name left outside a value entry does not count`() {
        write("eu_anifantakis_ksafe_datastore_secrets.preferences_pb", "__ksafe_meta_tmdb.ownKey__ ksafe_key_secrets:tmdb.ownKey")

        assertFalse(stored())
    }

    @Test
    fun `an entry is found in either storage format`() {
        for (suffix in listOf(".preferences_pb", ".ksafe.json")) {
            directory.deleteRecursively()
            write("eu_anifantakis_ksafe_datastore_secrets$suffix", "__ksafe_value_tmdb.ownKey")

            assertTrue(stored(), suffix)
        }
    }

    @Test
    fun `a store that cannot be read counts as holding it`() {
        File(directory, "eu_anifantakis_ksafe_datastore_secrets.preferences_pb").mkdirs()

        assertTrue(stored())
    }
}
