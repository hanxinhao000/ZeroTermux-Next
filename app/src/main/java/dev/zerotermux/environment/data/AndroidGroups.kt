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

    /** The name libc resolves for the app's uid ("u0_a208"); bionic names every app uid. */
    fun userName(): String = nativeUserName()
        ?: throw IllegalStateException("libc resolved no passwd name for the app's uid")

    /** Every group id the process belongs to that libc can name, primary gid first. */
    fun groups(): List<GuestGroup> = nativeGroups().toList()

    @JvmStatic
    private external fun nativeUserName(): String?

    @JvmStatic
    private external fun nativeGroups(): Array<GuestGroup>
}
