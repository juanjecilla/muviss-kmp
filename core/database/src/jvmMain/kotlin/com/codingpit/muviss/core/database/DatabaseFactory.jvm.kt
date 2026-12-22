package com.codingpit.muviss.core.database

import app.cash.sqldelight.async.coroutines.synchronous
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.db.SqlSchema
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import kotlinx.coroutines.runBlocking
import java.io.File
import java.sql.SQLException
import java.util.Properties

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

    /** Where the database file lives. Desktop keeps its process lock beside it (ADR 0042). */
    val dataDirectory: File get() = directory

    /**
     * True when the database exists and is already at this build's schema. Reads only: it never
     * creates or migrates, so a scheduled background run can stay out of an upgrade (ADR 0042).
     */
    fun isSchemaCurrent(): Boolean {
        val databaseFile = File(directory, DATABASE_FILE_NAME)
        if (!databaseFile.exists()) return false
        val driver = ImmediateTransactionSqliteDriver("jdbc:sqlite:${databaseFile.absolutePath}")
        return try {
            driver.userVersion() == MuvissDatabase.Schema.version
        } finally {
            driver.close()
        }
    }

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
    openAndMigrate(databaseFile, schema)
}

/**
 * [createFileDriver] without the in-process lock, so it has to be safe against another *process* on the same file:
 * two instances opened right after an update, or one of them and the scheduled background check (ADR 0042).
 * Separate so a test can run two opens at once, which [createLock] would otherwise serialize.
 */
internal fun openAndMigrate(databaseFile: File, schema: SqlSchema<QueryResult.Value<Unit>>): SqlDriver {
    val url = "jdbc:sqlite:${databaseFile.absolutePath}"
    val driver = ImmediateTransactionSqliteDriver(url)
    val targetVersion = schema.version
    if (driver.userVersion() >= targetVersion) return driver

    // The version read above holds no lock, so another process may be creating or migrating this file right now.
    // It is read again inside the immediate transaction, which only one process can hold: the second one waits
    // there and then finds nothing left to do. The long timeout is for that wait.
    val upgrade = ImmediateTransactionSqliteDriver(url, Properties().apply { setProperty("busy_timeout", UPGRADE_BUSY_TIMEOUT_MS) })
    var from = 0L
    try {
        inTransaction(upgrade) {
            from = upgrade.userVersion()
            when {
                from >= targetVersion -> return@inTransaction
                from == 0L && !upgrade.hasTables() -> schema.create(upgrade)
                else -> schema.migrate(upgrade, from, targetVersion)
            }
            upgrade.setUserVersion(targetVersion)
        }
    } catch (e: SQLException) {
        throw IllegalStateException(unmigratable(databaseFile.name, from, targetVersion, e), e)
    }
    return driver
}

private const val UPGRADE_BUSY_TIMEOUT_MS = "60000"

private fun SqlDriver.hasTables(): Boolean = executeQuery(
    identifier = null,
    sql = "SELECT count(*) FROM sqlite_master WHERE type = 'table';",
    mapper = { cursor -> QueryResult.Value(cursor.next().value && (cursor.getLong(0) ?: 0L) > 0L) },
    parameters = 0,
    binders = null,
).value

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
 * The OS-appropriate per-user application-data directory for Muviss, created
 * on demand. Mirrors the conventions each desktop OS expects:
 * - macOS: `~/Library/Application Support/Muviss`
 * - Windows: `%APPDATA%\Muviss` (falls back to the user home if unset)
 * - Linux/other: `$XDG_DATA_HOME/Muviss`, or `~/.local/share/Muviss`
 */
internal fun appDataDirectory(): File {
    val userHome = System.getProperty("user.home")
    val osName = System.getProperty("os.name")?.lowercase().orEmpty()
    val baseDir = when {
        osName.contains("mac") || osName.contains("darwin") ->
            File(userHome, "Library/Application Support")

        osName.contains("win") ->
            File(System.getenv("APPDATA") ?: userHome)

        else ->
            File(System.getenv("XDG_DATA_HOME") ?: "$userHome/.local/share")
    }
    return File(baseDir, "Muviss")
}
