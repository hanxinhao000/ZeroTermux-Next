package dev.zerotermux.environment.data

/**
 * Chroot environment ids whose backup export is running. A session or plugin
 * script launch for one of them would mount the rootfs while tar is reading
 * it and leak the mounted content into the package, so every launch path —
 * terminal start, session attach, plugin script — refuses while the id is
 * registered. The exporter registers the id for its whole run, plan through
 * pack, and removes it in a finally; only chroot exports register, so a hit
 * always means a chroot pack is in flight.
 */
internal object ChrootExportGate {
    private val ids = mutableSetOf<Long>()

    @Synchronized
    fun begin(id: Long) {
        ids += id
    }

    @Synchronized
    fun end(id: Long) {
        ids -= id
    }

    @Synchronized
    fun exporting(id: Long): Boolean = id in ids
}
