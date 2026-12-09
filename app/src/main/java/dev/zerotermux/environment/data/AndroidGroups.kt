package dev.zerotermux.environment.data

import dev.zerotermux.runtime.data.GuestGroup

/**
 * The credentials the app process runs with on the Android side, read through libc so the
 * names are the ones `id` reports. Rootfs setup copies them into the guest's /etc/group:
 * without an entry every gid the process carries prints "cannot find name for group ID"
 * at login (proot-distro's register_android_ids does the same for its containers).
 */
internal object AndroidGroups {

    init {
        System.loadLibrary("ztpty")
    }

    /** The name libc resolves for the app's uid ("u0_a208"), or null when it has none. */
    fun userName(): String? = nativeUserName()

    /** Every group id the process belongs to that libc can name, primary gid first. */
    fun groups(): List<GuestGroup> = parseGroupLines(nativeGroupIds())

    @JvmStatic
    private external fun nativeUserName(): String?

    @JvmStatic
    private external fun nativeGroupIds(): Array<String>
}

/** "<gid>\t<name>" lines from ids.c become GuestGroup entries; bad lines drop out. */
internal fun parseGroupLines(lines: Array<String>): List<GuestGroup> =
    lines.mapNotNull { line ->
        val gid = line.substringBefore('\t').toIntOrNull() ?: return@mapNotNull null
        val name = line.substringAfter('\t', "").takeIf { it.isNotEmpty() }
            ?: return@mapNotNull null
        GuestGroup(gid, name)
    }.distinctBy { it.gid }
