package dev.zerotermux.environment

/**
 * Where an environment's file install stands — a catalog rootfs's download-and-install or
 * a Termux environment's bootstrap install; the installers in data/ report it and the
 * environment card and the creation screen read it. [Idle] means nothing is running — the
 * files may or may not be on disk yet.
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
     *  [phase] is the step it failed in, so the progress view can mark it. [unpackFailure] is
     *  the archive verdict when the unpacker itself refused the package — null for failures
     *  that never produced one (a dropped connection, a failed rename, a killed setup). */
    data class Failed(
        val reason: EnvironmentFailure.Install,
        val phase: Phase,
        val unpackFailure: UnpackFailure? = null,
    ) : RootfsInstall
}

/**
 * Why unpacking a rootfs archive failed; the unpacker reports it and [RootfsInstall.Failed]
 * carries it so the failure page can say what actually went wrong instead of a generic
 * "installation failed". Every kind is deterministic except [NoSpace].
 */
internal enum class UnpackFailure {
    /** The format, compression or archive subtree is one this build does not unpack. */
    Unsupported,

    /** A member would land outside the rootfs. */
    Unsafe,

    /** The filesystem reported it is out of space. */
    NoSpace,

    /** The archive is damaged: a member ended early or the reader rejected its structure. */
    Malformed,

    /** Reading or writing a member failed. */
    Io,

    /** The unpacked content exceeds the size cap. */
    TooLarge,
}

/**
 * The status and failure an environment's file install gives its card. [onDisk] is the
 * backend's own "the files are all there" check — only it knows which marker proves that —
 * asked for [Idle]; [ready] is what a finished install reads as, which is not always
 * [EnvironmentStatus.Ready]: a chroot environment can still owe its ownership restore.
 */
internal fun RootfsInstall.cardStatus(
    onDisk: Boolean,
    ready: Pair<EnvironmentStatus, EnvironmentFailure?>,
): Pair<EnvironmentStatus, EnvironmentFailure?> = when (this) {
    RootfsInstall.Installed -> ready
    is RootfsInstall.Failed -> EnvironmentStatus.Failed to reason
    is RootfsInstall.Installing -> EnvironmentStatus.Starting to null
    is RootfsInstall.Interrupted -> EnvironmentStatus.Stopped to null
    RootfsInstall.Idle -> if (onDisk) ready else EnvironmentStatus.Stopped to null
}
