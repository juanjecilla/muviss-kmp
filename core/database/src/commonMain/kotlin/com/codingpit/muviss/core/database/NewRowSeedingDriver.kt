package com.codingpit.muviss.core.database

import app.cash.sqldelight.Transacter
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlCursor
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.db.SqlPreparedStatement
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Supplies the region a fresh install's `appSettings` row starts on (#1304). Implemented by `:feature:settings:data`. */
fun interface NewRowRegionSource {
    fun region(): String
}

/**
 * Seeds a brand-new `appSettings` row with the device's region before any statement reaches the database (#1304).
 *
 * Every row creator (`ensureRow`, bare or through a repository) runs through this driver, so whichever one a fresh
 * install reaches first creates the row with the seeded region. Onboarding, Settings and the background readers
 * all run through the same driver, which is why the seed lives here and not in each module.
 *
 * The seed is `INSERT OR IGNORE`: a row that already exists is never touched, and the seeded row has no display
 * preference stamp and is not dirty, so it cannot beat another device's or a backup's real choice. The statements
 * are the same as `AppSettings.sq`'s `ensureRowForRegion`, which also records the seed as a seed (`'_regionSeeded'`)
 * so a later edit of another preference cannot turn it into a choice; keep the two in step.
 *
 * It runs once, before the first statement or transaction. A transaction seeds before it begins, so a rollback
 * cannot take the row away while [seeded] still says it is there. On the native drivers that is synchronous (the first answer is a
 * `QueryResult.Value`). On web the first answer is an `AsyncValue`, so every statement waits for the seed under a
 * mutex until it has landed.
 */
class NewRowSeedingDriver(
    private val delegate: SqlDriver,
    private val region: () -> String = { DEFAULT_REGION },
) : SqlDriver by delegate {

    private val mutex = Mutex()
    private var seeded = false

    override fun newTransaction(): QueryResult<Transacter.Transaction> = afterSeed { delegate.newTransaction() }

    override fun execute(
        identifier: Int?,
        sql: String,
        parameters: Int,
        binders: (SqlPreparedStatement.() -> Unit)?,
    ): QueryResult<Long> = afterSeed { delegate.execute(identifier, sql, parameters, binders) }

    override fun <R> executeQuery(
        identifier: Int?,
        sql: String,
        mapper: (SqlCursor) -> QueryResult<R>,
        parameters: Int,
        binders: (SqlPreparedStatement.() -> Unit)?,
    ): QueryResult<R> = afterSeed { delegate.executeQuery(identifier, sql, mapper, parameters, binders) }

    private fun <T> afterSeed(statement: () -> QueryResult<T>): QueryResult<T> {
        if (seeded) return statement()
        return when (seedStatement()) {
            is QueryResult.Value -> {
                seeded = true
                statement()
            }

            // The seed was not run, only described: it runs under the mutex, once, before this statement.
            is QueryResult.AsyncValue -> QueryResult.AsyncValue {
                ensureSeeded()
                statement().await()
            }
        }
    }

    private suspend fun ensureSeeded() = mutex.withLock {
        if (!seeded) {
            val region = region()
            flagStatement(region).await()
            rowStatement(region).await()
            seeded = true
        }
    }

    // The flag first, while no row exists, then the row: see `ensureRowForRegion`. On the native drivers both run
    // here; on web the first answer is only a description, and [ensureSeeded] runs both.
    private fun seedStatement(): QueryResult<Long> {
        val region = region()
        return when (val flag = flagStatement(region)) {
            is QueryResult.Value -> rowStatement(region)
            is QueryResult.AsyncValue -> flag
        }
    }

    private fun flagStatement(region: String): QueryResult<Long> = delegate.execute(null, FLAG_SQL, 1) { bindString(0, region) }

    private fun rowStatement(region: String): QueryResult<Long> = delegate.execute(null, SEED_SQL, 1) { bindString(0, region) }

    companion object {
        const val DEFAULT_REGION: String = "US"

        // The seed's provenance (#1304): the region is the device's, not a choice, until a write changes it.
        private const val FLAG_SQL = "INSERT OR REPLACE INTO syncCursor(tableName, seq) SELECT '_regionSeeded', 1 WHERE ? <> 'US' AND NOT EXISTS (SELECT 1 FROM appSettings WHERE id = 0)"

        private const val SEED_SQL = "INSERT OR IGNORE INTO appSettings(id, theme, language, region, notificationsEnabled) VALUES (0, 'SYSTEM', '', ?, 0)"
    }
}
