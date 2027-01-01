package com.codingpit.muviss.feature.settings.ui

import androidx.compose.runtime.Composable
import com.codingpit.muviss.core.common.erase.DataEraseFence

/**
 * Platform hand-off for the exported JSON. Android opens the system share
 * sheet; other targets fall back to a best-effort local file write (or a
 * no-op where even that isn't meaningful yet) — see each `DataExporter.<platform>.kt`.
 */
interface DataExporter {
    /**
     * Returns once the platform has the JSON, or the person cancelled. Throws when it could not be
     * handed over; the screen shows that as an export error.
     *
     * A platform that keeps its own copy writes it through [DataEraseFence.Guarded.write], so an
     * export read before Delete all data leaves no file after it (#1693).
     */
    suspend fun export(export: DataEraseFence.Guarded<String>, fileName: String)
}

/**
 * Builds the platform [DataExporter]. Android needs a `Context` read from
 * the composition (same reason `rememberDatabaseDriverFactory` in
 * `app/shared` does); every other target constructs one with no arguments.
 */
@Composable
expect fun rememberDataExporter(): DataExporter
