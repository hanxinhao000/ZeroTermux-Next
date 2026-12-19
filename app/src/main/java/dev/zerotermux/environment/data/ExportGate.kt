package dev.zerotermux.environment.data

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Environment ids whose backup export is running. A session or plugin script
 * launch for one of them would write into the tree tar is reading — for chroot
 * it would also mount the rootfs mid-pack and leak the mounted content into
 * the package — so every launch path — terminal start, session attach, plugin
 * script — refuses while the id is registered. The exporter registers the id
 * for its whole run, plan through pack, and removes it in a finally; every
 * exportable runtime registers, so a hit always means a pack is in flight.
 */
internal object ExportGate {
    private val ids = MutableStateFlow<Set<Long>>(emptySet())

    /** The environments being packed right now; the program host stops and holds their programs. */
    val exportingIds: StateFlow<Set<Long>> = ids.asStateFlow()

    fun begin(id: Long) {
        ids.update { it + id }
    }

    fun end(id: Long) {
        ids.update { it - id }
    }

    fun exporting(id: Long): Boolean = id in ids.value
}
