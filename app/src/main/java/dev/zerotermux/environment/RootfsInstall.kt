package dev.zerotermux.environment

/**
 * Where a rootfs environment's download-and-install stands; the installer in data/ reports it and
 * the environment card and the creation screen read it. [Idle] means nothing is running — the
 * rootfs may or may not be on disk yet.
 */
internal sealed interface RootfsInstall {
    /** The three steps an install goes through, in order. */
    enum class Phase { Download, Unpack, Setup }

    data object Idle : RootfsInstall

    /** The rootfs is unpacked and configured; sessions may attach a real process. */
    data object Installed : RootfsInstall

    /**
     * The last process died mid-install: `.installing` is on disk without `.install-failed`.
     * Nothing is running, but the partial state resumes where it stopped — a normal launch
     * picks it up again while repair mode leaves it waiting for the user.
     */
    data class Interrupted(val phase: Phase) : RootfsInstall

    data class Installing(
        val phase: Phase,
        val downloadedBytes: Long = 0,
        val totalBytes: Long = 0,
        val unpackedBytes: Long = 0,
        val unpackedTotal: Long = 0,
    ) : RootfsInstall

    /** [reason] maps onto the same messages the environment card shows for a failed install;
     *  [phase] is the step it failed in, so the progress view can mark it. */
    data class Failed(val reason: EnvironmentFailure.Install, val phase: Phase) : RootfsInstall
}
