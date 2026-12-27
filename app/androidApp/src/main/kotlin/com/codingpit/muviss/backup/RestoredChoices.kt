package com.codingpit.muviss.backup

/**
 * What a phone restored from Device Backup must choose again rather than inherit (ADR 0034, #1977).
 *
 * The backup carries the whole library database, `appSettings` included, so a restored phone would otherwise start
 * with the source phone's settings. Most of them only shape what the person sees. "Include in assistant list"
 * (`specialsLeftInAssistant`, #1459) is different: it lets apps Android authorizes on *this* phone read more of the
 * library through AppFunctions, so the agent turns it off after a restore and it has to be turned on there. The
 * reset is best effort: if it fails, the restored value stays (#2011).
 */
internal object RestoredChoices {

    /**
     * Run against the restored database before the app opens it. A missing row changes nothing. On a database from
     * before the column existed it fails, which is fine: the migration that adds the column gives it its default, off.
     */
    const val RESET_SQL = "UPDATE appSettings SET specialsLeftInAssistant = 0 WHERE id = 0"
}
