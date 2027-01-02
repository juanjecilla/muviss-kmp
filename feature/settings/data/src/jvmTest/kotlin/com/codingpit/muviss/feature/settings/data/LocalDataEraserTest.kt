@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.codingpit.muviss.feature.settings.data

import app.cash.sqldelight.async.coroutines.awaitAsList
import app.cash.sqldelight.async.coroutines.awaitAsOne
import app.cash.sqldelight.async.coroutines.awaitAsOneOrNull
import com.codingpit.muviss.core.common.AppDispatchers
import com.codingpit.muviss.core.common.AppVersion
import com.codingpit.muviss.core.common.erase.DataEraseFence
import com.codingpit.muviss.core.common.erase.ExportedFiles
import com.codingpit.muviss.core.common.secrets.InMemorySecretStore
import com.codingpit.muviss.core.common.secrets.SecretStore
import com.codingpit.muviss.core.common.widget.WidgetRefresher
import com.codingpit.muviss.core.database.MuvissDatabase
import com.codingpit.muviss.core.network.tmdb.OwnTmdbKey
import com.codingpit.muviss.core.network.tmdb.SaveOwnKeyResult
import com.codingpit.muviss.core.sync.NoOpSyncBackend
import com.codingpit.muviss.core.sync.OAuthProvider
import com.codingpit.muviss.core.sync.ServerEntitlement
import com.codingpit.muviss.core.sync.SyncBackend
import com.codingpit.muviss.core.sync.SyncBackendId
import com.codingpit.muviss.core.sync.SyncChangeSet
import com.codingpit.muviss.core.sync.SyncCursor
import com.codingpit.muviss.core.sync.SyncIdleLock
import com.codingpit.muviss.core.sync.SyncPage
import com.codingpit.muviss.core.sync.SyncSession
import com.codingpit.muviss.core.sync.SyncTable
import com.codingpit.muviss.core.testing.FakeClock
import com.codingpit.muviss.core.testing.inMemoryDatabase
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** EPIC 29 (#72): Settings > Delete all data leaves a fresh install behind. */
class LocalDataEraserTest {

    private val dispatchers = object : AppDispatchers {
        override val default = UnconfinedTestDispatcher()
        override val io = default
    }

    @Test
    fun `after deleting everything the export is a fresh install's`() = runTest {
        val database = inMemoryDatabase()
        val repository = SqlDelightSettingsRepository(
            database.appSettingsQueries,
            ExportQueries(database),
            dispatchers,
            FakeClock(1L),
            AppVersion("1", 1L),
            database,
        )
        val fixture = javaClass.getResource("/backups/v1-export.json")!!.readText()
        SqlDelightBackupRestorer(database, dispatchers).restore(fixture)
        database.mediaListQueries.upsertList("list-1", "Rainy day", 1L, 1L, false, false)
        database.appSettingsQueries.ensureRow()
        database.appSettingsQueries.updateTheme("DARK")
        database.profileQueries.ensureRow()
        database.profileQueries.updateDisplayName("Juanje")
        database.syncCursorQueries.upsert("collectionEntry", 42L)
        database.remoteConfigCacheQueries.updateIfChanged(value = "{}", key = "config")
        database.remoteConfigCacheQueries.insertIfAbsent(key = "config", value = "{}")
        database.mutedGenreQueries.upsert("movie", 27L, "Horror", deleted = false, isDirty = true, updatedAtEpochMs = 1L)
        database.mutedGenreChoiceQueries.upsert(defaultsAtChoice = "", updatedAtEpochMs = 1L, isDirty = true)
        database.triageDeckCursorQueries.upsert("movie|any|-|en-US", 2L, 2L, 2L, 2L, 1L)
        database.discoverCacheQueries.upsert(cacheKey = "genres:tv|en-US", json = "[]", fetchedAtEpochMs = 1L)
        database.forYouCacheQueries.upsert(cacheKey = "foryou:0000000000000001", json = "{}")
        val erasures = DataEraseFence()
        val secrets = InMemorySecretStore()
        val ownKey = OwnTmdbKey(secrets, HttpClient(MockEngine { respond("{}", HttpStatusCode.OK) }), erasures)
        secrets.put(OwnTmdbKey.STORE_NAME, "c".repeat(32))
        secrets.put("something-else", "x")

        var widgetRefreshes = 0
        SqlDelightLocalDataEraser(
            database,
            dispatchers,
            ownKey,
            secrets,
            widgetRefresher = WidgetRefresher { widgetRefreshes++ },
            syncBackend = NoOpSyncBackend(),
            erasures = erasures,
        ).deleteAllData()

        val export = Json.decodeFromString<MuvissDataExport>(repository.exportData())
        assertTrue(export.collection.isEmpty() && export.progress.isEmpty() && export.plays.isEmpty())
        assertTrue(export.triage.isEmpty() && export.lists.isEmpty() && export.snoozes.isEmpty())
        assertTrue(export.mutedGenres.isEmpty() && export.mutedGenreChoice == null, "Muted Genres decisions and the choice are the person's own data")
        assertEquals(null, database.triageDeckCursorQueries.selectByKey("movie|any|-|en-US").awaitAsOneOrNull(), "the deck's saved position is this device's, and goes too")
        assertEquals(null, database.discoverCacheQueries.selectByKey("genres:tv|en-US").awaitAsOneOrNull(), "stored Discover answers are this install's cache, and go too")
        assertEquals(null, database.forYouCacheQueries.selectByKey("foryou:0000000000000001").awaitAsOneOrNull(), "the For you copy is this install's cache too (#785)")
        assertEquals(null, export.profile, "the profile row is gone until something reads it again")
        assertTrue(database.syncCursorQueries.selectAll().awaitAsList().isEmpty())
        assertEquals(null, database.remoteConfigCacheQueries.selectByKey("config").awaitAsOneOrNull(), "the cached remote config is a cache of this install")
        assertEquals(null, secrets.get(OwnTmdbKey.STORE_NAME), "the Own TMDB Key goes with everything else")
        assertEquals(null, secrets.get("something-else"), "and so does any other secret: the store is wiped, not one entry")
        assertEquals(1, widgetRefreshes, "the home-screen widgets are told, or they keep showing the old library (#317)")
        database.appSettingsQueries.ensureRow()
        assertEquals("SYSTEM", database.appSettingsQueries.selectSettings().awaitAsOne().theme)
    }

    /** The re-seeded region is a seed, as on a fresh install: the erase's cursor wipe must not drop that (#1304). */
    @Test
    fun `after deleting everything the device's region is seeded again, as a seed`() = runTest {
        val database = inMemoryDatabase()
        database.appSettingsQueries.ensureRow()
        database.appSettingsQueries.updateRegionStamped("FR", 100L).await()
        val erasures = DataEraseFence()
        val secrets = InMemorySecretStore()
        val ownKey = OwnTmdbKey(secrets, HttpClient(MockEngine { respond("{}", HttpStatusCode.OK) }), erasures)

        SqlDelightLocalDataEraser(
            database,
            dispatchers,
            ownKey,
            secrets,
            widgetRefresher = WidgetRefresher {},
            syncBackend = NoOpSyncBackend(),
            erasures = erasures,
            newRowRegion = { "ES" },
        ).deleteAllData()

        assertEquals("ES", database.appSettingsQueries.selectSettings().awaitAsOne().region)
        assertTrue(database.appSettingsQueries.selectRegionSeeded().awaitAsOne(), "the erase leaves a fresh install's seed, not a choice")
    }

    @Test
    fun `a backup choice made before deleting everything does not come back after it`() = runTest {
        val database = inMemoryDatabase()
        val writes = DeviceBackupWrites()
        val queuedIo = object : AppDispatchers {
            override val default = StandardTestDispatcher(testScheduler)
            override val io = default
        }
        val repository = SqlDelightSettingsRepository(
            database.appSettingsQueries,
            ExportQueries(database),
            queuedIo,
            FakeClock(1L),
            AppVersion("1", 1L),
            database,
            writes,
        )
        val erasures = DataEraseFence()
        val secrets = InMemorySecretStore()
        val ownKey = OwnTmdbKey(secrets, HttpClient(MockEngine { respond("{}", HttpStatusCode.OK) }), erasures)

        // The tap parks at the hop to io; Delete all data then runs to completion before it lands.
        launch(start = CoroutineStart.UNDISPATCHED) { repository.setDeviceBackupEnabled(true) }
        SqlDelightLocalDataEraser(
            database,
            dispatchers,
            ownKey,
            secrets,
            writes,
            widgetRefresher = WidgetRefresher {},
            syncBackend = NoOpSyncBackend(),
            erasures = erasures,
        ).deleteAllData()
        advanceUntilIdle()

        // The row comes back as a fresh install's (#1304), and the tap parked before the erase did not land on it (#82).
        val row = database.appSettingsQueries.selectSettings().awaitAsOne()
        assertEquals(false, row.deviceBackupEnabled)
        assertEquals(null, row.displayPreferencesUpdatedAtEpochMs)
        // The one row the erase writes: when it ran, so a tap in another process made before it is dropped (#82).
        assertTrue(database.localEraseQueries.selectLastErase().awaitAsOneOrNull() != null, "Delete all data stamps localErase")
    }

    @Test
    fun `erasing while signed in signs out before anything is erased and clears the owner`() = runTest {
        val database = inMemoryDatabase()
        signedIn(database)
        var ownerWhenSigningOut: String? = null
        val backend = RecordingSyncBackend {
            ownerWhenSigningOut = database.syncStateQueries.selectState().awaitAsOneOrNull()?.ownerAccountId
        }

        eraser(database, backend).deleteAllData()

        assertEquals(1, backend.signOuts)
        assertEquals("account-1", ownerWhenSigningOut, "the owner is still there at sign-out, so the erase has not started yet")
        assertEquals(null, database.syncStateQueries.selectState().awaitAsOneOrNull(), "the owner is cleared with the rest of the sync state")
        assertEquals(null, database.syncAccountQueries.selectAccount().awaitAsOne().userId, "the persisted session is gone")
    }

    @Test
    fun `a sign-out that fails offline still erases everything and clears the session`() = runTest {
        val database = inMemoryDatabase()
        signedIn(database)
        database.mediaListQueries.upsertList("list-1", "Rainy day", 1L, 1L, false, false)
        val backend = RecordingSyncBackend(failure = IllegalStateException("offline"))

        eraser(database, backend).deleteAllData()

        assertEquals(1, backend.signOuts)
        assertEquals(0, database.mediaListQueries.selectAllListsForExport().awaitAsList().size, "the library is erased although the server did not confirm the sign-out")
        assertEquals(null, database.syncStateQueries.selectState().awaitAsOneOrNull())
        assertEquals(null, database.syncAccountQueries.selectAccount().awaitAsOne().userId, "a restart must not restore the session")
    }

    @Test
    fun `the sign-out and the erase both run with no sync in flight`() = runTest {
        val database = inMemoryDatabase()
        signedIn(database)
        val events = mutableListOf<String>()
        val idle = object : SyncIdleLock {
            override suspend fun runIdle(block: suspend () -> Unit) {
                events += "idle"
                block()
                events += "released"
            }
        }
        val backend = RecordingSyncBackend { events += "sign-out" }

        eraser(database, backend, idle).deleteAllData()

        assertEquals(listOf("idle", "sign-out", "released"), events)
        assertEquals(null, database.syncStateQueries.selectState().awaitAsOneOrNull(), "erased inside the lock")
    }

    @Test
    fun `an erase whose caller is cancelled during sign-out still finishes`() = runTest {
        val database = inMemoryDatabase()
        signedIn(database)
        database.mediaListQueries.upsertList("list-1", "Rainy day", 1L, 1L, false, false)
        val backend = RecordingSyncBackend { throw CancellationException("screen closed") }

        val erase = launch { eraser(database, backend).deleteAllData() }
        erase.join()

        assertEquals(0, database.mediaListQueries.selectAllListsForExport().awaitAsList().size, "a closed screen does not leave a half-erased library")
        assertEquals(null, database.syncAccountQueries.selectAccount().awaitAsOne().userId)
    }

    @Test
    fun `a write requested before deleting everything is dropped by it, and one requested after is kept`() = runTest {
        val database = inMemoryDatabase()
        val erasures = DataEraseFence()
        val requestedBefore = erasures.request()

        eraser(database, NoOpSyncBackend(), erasures = erasures).deleteAllData()

        assertEquals(false, erasures.write(requestedBefore) { error("a write from before the erase must not run") })
        assertEquals(true, erasures.write(erasures.request()) {}, "a request begun after the erase is not fenced off")
    }

    @Test
    fun `a key save held across deleting everything is not stored by it`() = runTest {
        val database = inMemoryDatabase()
        val erasures = DataEraseFence()
        val secrets = InMemorySecretStore()
        val answer = CompletableDeferred<Unit>()
        val tmdb = HttpClient(
            MockEngine {
                answer.await()
                respond("{}", HttpStatusCode.OK)
            },
        )
        val ownKey = OwnTmdbKey(secrets, tmdb, erasures)

        // TMDB is still answering when Delete all data runs through the real eraser.
        val saving = async { ownKey.save("b".repeat(32)) }
        runCurrent()
        SqlDelightLocalDataEraser(
            database,
            dispatchers,
            ownKey,
            secrets,
            widgetRefresher = WidgetRefresher {},
            syncBackend = NoOpSyncBackend(),
            erasures = erasures,
        ).deleteAllData()
        answer.complete(Unit)

        assertNotEquals(SaveOwnKeyResult.Saved, saving.await(), "a key checked before the erase is not reported as saved")
        assertNull(secrets.get(OwnTmdbKey.STORE_NAME), "nor stored after the erase wiped the store")
    }

    @Test
    fun `the last export goes with everything else, and one that cannot be deleted does not stop the erase`() = runTest {
        val database = inMemoryDatabase()
        signedIn(database)
        var cleared = 0
        val exports = object : ExportedFiles {
            override suspend fun clear() {
                cleared++
                error("the file is locked")
            }
        }

        assertFailsWith<IllegalStateException> { eraser(database, NoOpSyncBackend(), exportedFiles = exports).deleteAllData() }

        assertEquals(1, cleared)
        assertNull(database.syncStateQueries.selectState().awaitAsOneOrNull())
    }

    @Test
    fun `the last export is removed before the library, so a death between the two strands no copy`() = runTest {
        val database = inMemoryDatabase()
        signedIn(database)
        var libraryStillThereWhenCleared = false
        val exports = object : ExportedFiles {
            override suspend fun clear() {
                libraryStillThereWhenCleared = database.syncStateQueries.selectState().awaitAsOneOrNull() != null
            }
        }

        eraser(database, NoOpSyncBackend(), exportedFiles = exports).deleteAllData()

        assertTrue(libraryStillThereWhenCleared)
    }

    @Test
    fun `the widgets are refreshed even when the last export cannot be cleared, and the failure is still thrown`() = runTest {
        val database = inMemoryDatabase()
        signedIn(database)
        var refreshed = 0
        val exports = object : ExportedFiles {
            override suspend fun clear() = error("the file is locked")
        }
        val eraser = SqlDelightLocalDataEraser(
            database,
            dispatchers,
            OwnTmdbKey(InMemorySecretStore(), HttpClient(MockEngine { respond("{}", HttpStatusCode.OK) }), DataEraseFence()),
            InMemorySecretStore(),
            widgetRefresher = WidgetRefresher { refreshed++ },
            syncBackend = NoOpSyncBackend(),
            erasures = DataEraseFence(),
            exportedFiles = exports,
        )

        val failure = assertFailsWith<IllegalStateException> { eraser.deleteAllData() }

        assertEquals("the file is locked", failure.message)
        assertEquals(1, refreshed)
        assertNull(database.syncStateQueries.selectState().awaitAsOneOrNull(), "the rows went as well")
    }

    @Test
    fun `a later failure is attached to the first, and every step still runs`() = runTest {
        val database = inMemoryDatabase()
        signedIn(database)
        val locked = { name: String -> IllegalStateException("$name is locked") }
        val failingStore = object : SecretStore by InMemorySecretStore() {
            override suspend fun clear(name: String) = throw locked("own key store")
            override suspend fun clearAll() = throw locked("keychain")
        }
        val writes = DeviceBackupWrites()
        val requestedBefore = writes.request()
        val eraser = SqlDelightLocalDataEraser(
            database,
            dispatchers,
            OwnTmdbKey(failingStore, HttpClient(MockEngine { respond("{}", HttpStatusCode.OK) }), DataEraseFence()),
            failingStore,
            writes,
            widgetRefresher = WidgetRefresher {},
            syncBackend = NoOpSyncBackend(),
            erasures = DataEraseFence(),
            exportedFiles = ExportedFiles.None,
        )

        val failure = assertFailsWith<IllegalStateException> { eraser.deleteAllData() }

        assertEquals("own key store is locked", failure.message)
        assertEquals(listOf("keychain is locked"), failure.suppressed.map { it.message })
        assertNull(database.syncStateQueries.selectState().awaitAsOneOrNull(), "the rows were erased before both failures")
        // The erase failed, but its rows went: a settings choice made before it was about the deleted row (#2008).
        assertEquals(false, writes.write(requestedBefore) { error("a choice for the deleted row must not run") })
    }

    @Test
    fun `the last export is cleared inside the erase fence, so an export after it cannot lose its file`() = runTest {
        val database = inMemoryDatabase()
        val fence = DataEraseFence()
        val countBeforeErase = fence.request()
        var countSeenByClear = -1L
        val exports = object : ExportedFiles {
            override suspend fun clear() {
                countSeenByClear = fence.request()
            }
        }

        eraser(database, NoOpSyncBackend(), erasures = fence, exportedFiles = exports).deleteAllData()

        // Inside the fence the count has not moved yet; after it, it would read countBeforeErase + 1.
        assertEquals(countBeforeErase, countSeenByClear)
    }

    @Test
    fun `the last export is cleared even when a step before it fails, and the original failure is kept`() = runTest {
        val database = inMemoryDatabase()
        var cleared = 0
        val exports = object : ExportedFiles {
            override suspend fun clear() {
                cleared++
            }
        }
        val failingSecrets = object : SecretStore by InMemorySecretStore() {
            override suspend fun clearAll() = error("the keychain is locked")
        }
        val eraser = SqlDelightLocalDataEraser(
            database,
            dispatchers,
            OwnTmdbKey(InMemorySecretStore(), HttpClient(MockEngine { respond("{}", HttpStatusCode.OK) }), DataEraseFence()),
            failingSecrets,
            widgetRefresher = WidgetRefresher {},
            syncBackend = NoOpSyncBackend(),
            erasures = DataEraseFence(),
            exportedFiles = exports,
        )

        val failure = assertFailsWith<IllegalStateException> { eraser.deleteAllData() }

        assertEquals("the keychain is locked", failure.message)
        assertEquals(1, cleared)
    }

    private fun eraser(
        database: MuvissDatabase,
        backend: SyncBackend,
        idle: SyncIdleLock = SyncIdleLock.None,
        erasures: DataEraseFence = DataEraseFence(),
        exportedFiles: ExportedFiles = ExportedFiles.None,
    ) = SqlDelightLocalDataEraser(
        database,
        dispatchers,
        OwnTmdbKey(InMemorySecretStore(), HttpClient(MockEngine { respond("{}", HttpStatusCode.OK) }), erasures),
        InMemorySecretStore(),
        widgetRefresher = WidgetRefresher {},
        syncBackend = backend,
        syncIdle = idle,
        erasures = erasures,
        exportedFiles = exportedFiles,
    )

    private suspend fun signedIn(database: MuvissDatabase) {
        database.syncStateQueries.ensureRow()
        database.syncStateQueries.setOwner("account-1")
        database.syncAccountQueries.ensureRow()
        database.syncAccountQueries.saveSession("SUPABASE", "account-1", null, "token", "refresh", 1L)
    }

    /** Records each sign-out; [failure] makes it throw, as a backend would on a local failure. */
    private class RecordingSyncBackend(
        private val failure: Throwable? = null,
        private val onSignOut: suspend () -> Unit = {},
    ) : SyncBackend {
        var signOuts = 0
        override val id = SyncBackendId.SUPABASE
        override val session: Flow<SyncSession?> = flowOf(null)
        override suspend fun signInAnonymously(): Result<SyncSession> = Result.failure(UnsupportedOperationException())
        override suspend fun beginOAuth(provider: OAuthProvider, redirectUri: String): Result<String> = Result.failure(UnsupportedOperationException())
        override suspend fun completeOAuth(authCode: String): Result<SyncSession> = Result.failure(UnsupportedOperationException())
        override suspend fun signOut() {
            onSignOut()
            signOuts++
            failure?.let { throw it }
        }
        override suspend fun push(changes: SyncChangeSet): Result<Unit> = Result.success(Unit)
        override suspend fun pull(after: Map<SyncTable, SyncCursor>, onPage: suspend (SyncPage) -> Unit): Result<Unit> = Result.success(Unit)
        override suspend fun syncGrantedUntil(): Long? = null
        override suspend fun refreshSession(): Result<SyncSession> = Result.failure(UnsupportedOperationException())
        override suspend fun fetchEntitlement(): Result<ServerEntitlement?> = Result.failure(UnsupportedOperationException())
        override suspend fun deleteAccount(accountId: String): Result<Unit> = Result.failure(UnsupportedOperationException())
    }
}
