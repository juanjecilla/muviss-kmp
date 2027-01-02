package com.codingpit.muviss.feature.progress.api

import com.codingpit.muviss.models.MediaId

/**
 * A title's episode catalog as it stood when a screen started loading it (#1408, #1409). Taken before that load
 * suspends and carried with the details it loads: a tick publishes the screen's catalog only while the token still
 * holds. [erasures] is the Delete all data count the token was taken under; [revision] is how many catalog writes the
 * title had by then.
 */
data class CatalogToken(val mediaId: MediaId, val erasures: Long, val revision: Long)

/** The [CatalogToken.revision] of a load whose time is unknown: no catalog write carries it, so a publish only adds. */
const val UNKNOWN_REVISION = -1L
