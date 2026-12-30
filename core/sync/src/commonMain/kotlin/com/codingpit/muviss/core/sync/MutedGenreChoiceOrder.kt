package com.codingpit.muviss.core.sync

/**
 * The order the Muted Genres choice marker is merged by (ADR 0036, #813): the **earliest** choice wins.
 *
 * The marker is a snapshot of the defaults in force when the person first chose, stamped with the moment of that
 * choice; it is never re-stamped after that. Two devices that chose under different code defaults must converge on
 * one snapshot, and the device that chose first keeps the set it chose, so the earlier stamp is the one that stays.
 * It is not last-write-wins: the server and every device apply this same order, and it ignores the dirty flag, so
 * a later unsent marker yields to an earlier one that arrives.
 *
 * A stamp of `0` is a legacy conversion (ADR 0036): a choice made before sync, whose time is unknown. It is not a
 * dated choice, so it yields to any dated one, as it always has, and is ordered as later than every real stamp.
 * Two `0`s, or two equal stamps, are broken by the snapshot itself, compared as UTF-8 bytes. Postgres compares the
 * same bytes under the `"C"` collation, so the server and the devices agree on a tie too, whatever the locale.
 */
object MutedGenreChoiceOrder {

    /** True when a marker stamped [stamp] under [defaults] is the earlier choice than one stamped [otherStamp] under [otherDefaults]. */
    fun isEarlier(stamp: Long, defaults: String, otherStamp: Long, otherDefaults: String): Boolean {
        val legacy = stamp == 0L
        val otherLegacy = otherStamp == 0L
        return when {
            // Two undated legacy conversions: the snapshot decides.
            legacy && otherLegacy -> compareUtf8(defaults, otherDefaults) < 0

            // A legacy conversion is never earlier than a dated choice, whatever its snapshot.
            legacy -> false

            otherLegacy -> true

            // Two dated choices: the earlier stamp, then the snapshot on a tie.
            stamp != otherStamp -> stamp < otherStamp

            else -> compareUtf8(defaults, otherDefaults) < 0
        }
    }

    private fun compareUtf8(a: String, b: String): Int {
        val x = a.encodeToByteArray()
        val y = b.encodeToByteArray()
        for (i in 0 until minOf(x.size, y.size)) {
            val diff = (x[i].toInt() and 0xFF) - (y[i].toInt() and 0xFF)
            if (diff != 0) return diff
        }
        return x.size - y.size
    }
}
