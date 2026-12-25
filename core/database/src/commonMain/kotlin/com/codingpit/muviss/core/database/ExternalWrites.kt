package com.codingpit.muviss.core.database

import app.cash.sqldelight.db.SqlDriver

/**
 * Re-runs the live queries over what a progress tick writes, after **another process** wrote it.
 *
 * SQLDelight tells only the listeners of the driver that made the write. The iOS widget extension ticks through
 * its own driver, so the app's screens would keep the old rows until something else wrote them. The names are
 * the tables `ProgressApi.setEpisodeSeen` can touch: the tick and its play, the library snapshot it raises, and
 * the episode catalog it may read through.
 */
fun SqlDriver.notifyExternalProgressWrite() {
    notifyListeners("episodeProgress", "episodePlay", "collectionEntry", "episode")
}
