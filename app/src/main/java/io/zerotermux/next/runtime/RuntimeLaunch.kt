package io.zerotermux.next.runtime

/**
 * Where the Termux prefix appears inside a Termux session. Termux packages are built for
 * this path, so PRoot binds the app's own prefix there.
 */
internal const val TERMUX_PREFIX = "/data/data/com.termux/files/usr"

/** Engines a rootfs environment can run under; the Termux environment always uses PRoot. */
internal enum class RootfsEngine { PRoot, ChrootNg }

/**
 * Everything needed to spawn an engine process: the executable, its arguments,
 * extra environment variables and the host-side working directory.
 */
internal data class LaunchSpec(
    /** Host path of the engine binary, e.g. <nativeLibraryDir>/libproot.so. */
    val executable: String,
    /** Arguments following [executable]; the guest program and its environment are inside them. */
    val arguments: List<String>,
    /** Variables to set on the spawned process, on top of the caller's own environment. */
    val environment: Map<String, String>,
    /** Host-side working directory; the guest working directory is an argument (-w). */
    val workingDirectory: String,
)

/** Paths and machine facts the launch builders need, all supplied by the caller. */
internal data class RuntimePaths(
    /** Directory holding the packaged engine binaries (libproot.so, libproot_loader.so, libchrootng.so). */
    val nativeLibraryDir: String,
    /** The app's files directory; the Termux prefix directories (usr, home, tcache) live under it. */
    val filesDir: String,
    /** PRoot's scratch directory, passed to it as PROOT_TMP_DIR. */
    val prootTempDir: String,
    /**
     * chroot-ng's TMPDIR: a private directory owned by the app with mode 0700.
     * It hosts chroot-ng's /dev/shm stand-in and its private /proc views; the
     * framework makes the files directory 0771, which chroot-ng rejects as a
     * temp parent, so it needs a directory of its own.
     */
    val chrootNgTempDir: String,
    /** uname -m style machine name ("aarch64", "x86_64") for PRoot's --kernel-release. */
    val machine: String,
    /**
     * Host path of the su the app's PATH resolves to, or null when there is none. Root
     * managers put theirs in a PATH directory (Magisk under /system_ext/bin or /system/bin),
     * and the pty spawn uses execve, which does no PATH search of its own.
     */
    val suPath: String?,
)

// The fake kernel identity is shared by PRoot's --kernel-release and the fake
// /proc/version so both tell the guest the same story.
internal const val FAKE_KERNEL_HOSTNAME = "localhost"
internal const val FAKE_KERNEL_RELEASE = "6.17.0-zerotermux"
internal const val FAKE_KERNEL_VERSION = "#1 SMP PREEMPT_DYNAMIC Fri, 10 Oct 2026 00:00:00 +0000"
