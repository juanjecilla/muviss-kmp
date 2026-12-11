package com.codingpit.muviss.di

import com.codingpit.muviss.core.common.secrets.InMemorySecretStore
import com.codingpit.muviss.core.common.secrets.SecretStore
import com.codingpit.muviss.core.database.DatabaseDriverFactory
import com.codingpit.muviss.core.database.MuvissDatabase
import org.koin.core.Koin
import org.koin.core.context.GlobalContext
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.core.module.Module
import org.koin.dsl.koinApplication
import org.koin.dsl.module
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertNotSame
import kotlin.test.assertSame

/**
 * Pins the premise behind [dropSharedSingletons] (#1130, #1193). `appModules` is one set of module objects, and a `single`
 * keeps its instance in the factory the module holds, so a graph built after another one from the same modules can
 * inherit the earlier graph's database. The graphs here are `koinApplication`s that are never closed, which is the case
 * the helper exists for. The `startKoin`/`stopKoin` case needs no helper and is pinned by the last test.
 *
 * The first test is the regression. It fails if the helper stops forgetting the cached singletons. The second is the
 * premise: it fails if Koin ever stops sharing them across graphs, which would make the helper unnecessary.
 */
class SharedSingletonsTest {

    @Test
    fun dropping_the_shared_singletons_gives_the_next_graph_its_own_database() {
        // An earlier test may have left a cached database behind; this test must start from none.
        dropSharedSingletons()
        val first = graph(createTempDirectory("muviss-shared-a").toFile()).get<MuvissDatabase>()

        dropSharedSingletons()
        val second = graph(createTempDirectory("muviss-shared-b").toFile()).get<MuvissDatabase>()

        assertNotSame(first, second, "the second graph reused the first graph's database")
    }

    @Test
    fun without_the_drop_a_later_graph_reuses_an_earlier_graphs_database() {
        // Start from no cached singletons, so `first` is built here and not inherited from an earlier test.
        dropSharedSingletons()
        val first = graph(createTempDirectory("muviss-shared-c").toFile()).get<MuvissDatabase>()

        val second = graph(createTempDirectory("muviss-shared-d").toFile()).get<MuvissDatabase>()

        assertSame(first, second, "appModules no longer shares singletons across graphs; dropSharedSingletons may be unnecessary")
    }

    @Test
    fun a_started_and_stopped_graph_gives_the_next_graph_fresh_singletons() {
        dropSharedSingletons()
        startKoin { modules(testModules(createTempDirectory("muviss-shared-e").toFile())) }
        val first = GlobalContext.get().get<MuvissDatabase>()
        stopKoin()

        startKoin { modules(testModules(createTempDirectory("muviss-shared-f").toFile())) }
        val second = GlobalContext.get().get<MuvissDatabase>()
        stopKoin()

        assertNotSame(first, second, "stopKoin left the first graph's database cached for the next graph")
    }

    private fun testModules(directory: java.io.File): List<Module> = appModules + module {
        single { DatabaseDriverFactory(directory) }
        single<SecretStore> { InMemorySecretStore() }
    }

    private fun graph(directory: java.io.File): Koin = koinApplication {
        modules(
            appModules + module {
                single { DatabaseDriverFactory(directory) }
                single<SecretStore> { InMemorySecretStore() }
            },
        )
    }.koin
}
