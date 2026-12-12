package com.codingpit.muviss.core.database

import app.cash.sqldelight.async.coroutines.synchronous
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.db.SqlSchema
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import kotlinx.coroutines.runBlocking
import java.io.File
import java.sql.SQLException

private const val DATABASE_FILE_NAME = "muviss.db"

/**
 * File-backed driver for desktop: the database lives under an
 * OS-appropriate app-data directory (see [appDataDirectory]) so the library,
 * progress, settings and profile persist across restarts. Schema is created
 * on first run; later runs migrate forward from the version stamped in the
 * file's `PRAGMA user_version` (see `docs/adr/0008-migration-baseline-and-deferred-web-persistence.md`).
 *
 * [directory] is defaulted rather than fixed so a test can point the whole
 * Koin graph at a temp directory — `:app:shared`'s `AppGraphTest` does, to
 * assemble the real app graph without writing to the developer's actual
 * app-data directory. Production callers construct it with no arguments, and
 * the `expect` declaration is satisfied by the default.
 *
 * jvmTest suites covering *repositories* deliberately bypass this: they
 * construct `JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)` directly and call
 * `MuvissDatabase.Schema.create(driver)` themselves, so they stay hermetic
 * and never touch the real file system. `DatabaseFactoryJvmTest` covers this
 * factory's own create/migrate-on-open logic against a temp directory via
 * [createFileDriver], since driving [create] itself would touch the real
 * per-user app-data directory.
 */
actual class DatabaseDriverFactory(private val directory: File = appDataDirectory()) {
    actual fun create(): SqlDriver = createFileDriver(directory)

    /** A file this app owns; there is nothing to warn anyone about. */
    actual val persistence: PersistenceStatus = AlwaysDurable
}

/**
 * The actual create-or-open-and-migrate logic, factored out of [create] so
 * tests can point it at a throwaway directory instead of the real
 * [appDataDirectory].
 */
internal fun createFileDriver(
    directory: File,
    // `.synchronous()` bridges `MuvissDatabase.Schema` (now `SqlSchema<QueryResult.AsyncValue<Unit>>`, see
    // `core/database`'s `build.gradle.kts` on `generateAsync`) back to the synchronous shape this factory has always
    // used. The parameter exists so a test can run a schema that fails part-way; production never passes one.
    schema: SqlSchema<QueryResult.Value<Unit>> = MuvissDatabase.Schema.synchronous(),
): SqlDriver = synchronized(createLock) {
    val databaseFile = File(directory, DATABASE_FILE_NAME)
    databaseFile.parentFile?.mkdirs()
    val isNewDatabase = !databaseFile.exists()

    val driver = ImmediateTransactionSqliteDriver("jdbc:sqlite:${databaseFile.absolutePath}")
    val targetVersion = schema.version
    if (isNewDatabase) {
        inTransaction(driver) {
            schema.create(driver)
            driver.setUserVersion(targetVersion)
        }
    } else {
        val currentVersion = driver.userVersion()
        if (currentVersion < targetVersion) {
            try {
                inTransaction(driver) {
                    schema.migrate(driver, currentVersion, targetVersion)
                    driver.setUserVersion(targetVersion)
                }
            } catch (e: SQLException) {
                driver.close()
                throw IllegalStateException(unmigratable(databaseFile.name, currentVersion, targetVersion, e), e)
            }
        }
    }
    driver
}

/**
 * Runs [block] as one transaction, so a stop anywhere inside it leaves the file as it was.
 *
 * A plain driver runs each statement of a migration in its own auto-committed step, and `30.sqm` rebuilds
 * `appSettings` in four of them (create, copy, drop, rename). A stop between them left `appSettings_rebuilt` behind,
 * so the next launch failed with "already exists", or left `appSettings` dropped (#1026's review). Inside this
 * transaction the create, copy, drop, rename and the `user_version` stamp commit or roll back together, and a stopped
 * open is simply run again from the old version. `ImmediateTransactionSqliteDriver` starts it with `BEGIN IMMEDIATE`.
 */
private fun inTransaction(driver: SqlDriver, block: () -> Unit) {
    // The generated database is the public way into a transaction, and its `transaction` is `suspend` because the
    // schema is generated async. A JDBC driver never suspends, and `runBlocking` keeps the block on this thread, which
    // is the thread whose connection the transaction holds. An exception from [block] rolls back and is rethrown.
    runBlocking { MuvissDatabase(driver).transaction { block() } }
}

/**
 * Says what a failed migration means, where SQLite's own text ("table syncCursor already
 * exists") does not (#453). A file stamped `user_version = N` whose tables are already ahead
 * of N was written by a build with different `.sqm` numbering — a feature branch, in practice,
 * since a released install only ever sees the numbering it shipped with. Only the file *name*
 * goes in the message: it ends up in crash reports, and the path carries the user's name.
 */
internal fun unmigratable(fileName: String, from: Long, to: Long, cause: SQLException): String = "Cannot migrate $fileName from schema version $from to $to (${cause.message}). " +
    "The file was probably written by a build with a different migration history; " +
    "move it aside to start with a fresh database."

/**
 * Serializes [createFileDriver]'s check-then-create. Desktop opens the
 * database twice at startup on two threads — crash reporting's consent read
 * on a background dispatcher (#124) and the Koin graph on `main` — and the
 * file-exists check, `Schema.create` and the `user_version` stamp are three
 * steps: two first opens both saw no file, both created, and the loser died
 * with "table appSettings already exists". Process-wide, not per directory,
 * because opens are two per launch and never contended otherwise.
 */
private val createLock = Any()

// `Schema.create`/`Schema.migrate` only run the .sq/.sqm statements — unlike
// AndroidSqliteDriver/NativeSqliteDriver, plain JdbcSqliteDriver does no
// version bookkeeping of its own, so callers must stamp `PRAGMA user_version`
// themselves. Skipping this would make every launch re-run `migrate(0, 1)`
// against an already-current database — harmless while there are no `.sqm`
// files yet, but silently wrong (e.g. a repeated `ALTER TABLE ADD COLUMN`
// would fail outright) the moment the first real migration ships.
private fun SqlDriver.userVersion(): Long = executeQuery(
    identifier = null,
    sql = "PRAGMA user_version;",
    mapper = { cursor -> QueryResult.Value(if (cursor.next().value) cursor.getLong(0) ?: 0L else 0L) },
    parameters = 0,
    binders = null,
).value

private fun SqlDriver.setUserVersion(version: Long) {
    execute(identifier = null, sql = "PRAGMA user_version = $version;", parameters = 0, binders = null)
}

/**
 * Environment variable that moves the whole data directory (the database) somewhere else. Set it to a
 * scratch directory to run the packaged app without touching the developer's library: `scripts/build-all.sh
 * --desktop-smoke` does, so its first-frame launch cannot migrate a real database (#1398). Unset or blank, the
 * per-user directory below is used. It is read on every launch, so a user who sets it by accident is told
 * nothing; it is documented here and in the build script rather than in the app.
 */
internal const val DATA_DIR_ENV = "MUVISS_DATA_DIR"

/**
 * The directory the database lives in: [DATA_DIR_ENV] when set, else the OS-appropriate per-user
 * application-data directory, created on demand. The per-user conventions each desktop OS expects:
 * - macOS: `~/Library/Application Support/Muviss`
 * - Windows: `%APPDATA%\Muviss` (falls back to the user home if unset)
 * - Linux/other: `$XDG_DATA_HOME/Muviss`, or `~/.local/share/Muviss`
 *
 * [env] is the environment lookup, a parameter so a test can drive it without changing the process's environment.
 */
internal fun appDataDirectory(env: (String) -> String? = System::getenv): File {
    env(DATA_DIR_ENV)?.takeIf { it.isNotBlank() }?.let { return File(it) }
    val userHome = System.getProperty("user.home")
    val osName = System.getProperty("os.name")?.lowercase().orEmpty()
    val baseDir = when {
        osName.contains("mac") || osName.contains("darwin") ->
            File(userHome, "Library/Application Support")

        osName.contains("win") ->
            File(env("APPDATA") ?: userHome)

        else ->
            File(env("XDG_DATA_HOME") ?: "$userHome/.local/share")
    }
    return File(baseDir, "Muviss")
}
