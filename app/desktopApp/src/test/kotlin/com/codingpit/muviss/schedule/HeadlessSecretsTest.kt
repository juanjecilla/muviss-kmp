package com.codingpit.muviss.schedule

import com.codingpit.muviss.core.common.secrets.SecretStore
import com.codingpit.muviss.core.database.DatabaseDriverFactory
import com.codingpit.muviss.desktopModules
import com.codingpit.muviss.feature.settings.api.SettingsApi
import com.codingpit.muviss.notifications.DesktopEpisodeRefresh
import org.koin.dsl.koinApplication
import org.koin.dsl.module
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertNotNull

class HeadlessSecretsTest {

    @Test
    fun `what a scheduled run resolves never builds the real secret store`() {
        val directory = Files.createTempDirectory("muviss-headless-graph").toFile()
        // Stands where the KSafe store is bound, so a lost override fails here and not in the machine's keychain.
        val trap = module { single<SecretStore> { error("The scheduled run built the real secret store.") } }
        val app = koinApplication {
            modules(desktopModules(DatabaseDriverFactory(directory)) + trap + headlessSecretsModule)
        }
        try {
            assertNotNull(app.koin.get<SettingsApi>())
            assertNotNull(app.koin.get<DesktopEpisodeRefresh>())
        } finally {
            app.close()
            directory.deleteRecursively()
        }
    }
}
