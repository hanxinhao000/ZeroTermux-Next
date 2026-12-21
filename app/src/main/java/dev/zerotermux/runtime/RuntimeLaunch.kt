package dev.zerotermux.runtime

import java.io.IOException
import java.nio.charset.StandardCharsets

/**
 * Where the Termux prefix appears inside a Termux session. Termux packages are built for
 * this path, so PRoot binds the app's own prefix there.
 */
internal const val TERMUX_PREFIX = "/data/data/com.termux/files/usr"

/**
 * The com.termux files directory as the guest sees it: the Termux prefix's parent, and
 * the guest-absolute path a restored Termux backup's staging tree stands for.
 */
internal const val TERMUX_FILES = "/data/data/com.termux/files"

/**
 * The app's own directory inside a Termux session's `apps` directory (which the environment
 * keeps beside usr and home), named by the application ID as Termux names its add-ons. The
 * plugin packages, plugin data and the helper library are bound under it, so nothing of the
 * app is mounted inside the prefix and `termux-restore` can clear `usr`.
 */
internal const val TERMUX_ZT_APPS = "/data/data/com.termux/files/apps/dev.zerotermux"

/** [TERMUX_ZT_APPS] under the environment directory on the host. */
internal const val TERMUX_ZT_APPS_RELATIVE = "files/apps/dev.zerotermux"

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
    /**
     * Commands handed to the root shell before caller-driven input. Non-interactive
     * callers feed the script through stdin. PTY launches run it as a shell file,
     * since su can flush the terminal input queue during startup. `-c` handling differs between them. The text ends with a newline;
     * the last command usually `exec`s so the child's exit status is the command's.
     */
    val stdinScript: String? = null,
    /**
     * Host directories the guest sees under other paths, from the engine's bind arguments.
     * A Termux session uses them to turn the host directory of its process back into the
     * guest path a new session starts in; engines that report none leave it empty.
     */
    val directoryBinds: List<ChrootBind> = emptyList(),
    /**
     * Path of libztroot.so on specs that go through su. Callers that must follow or end
     * the engine as root (the plugin runner's exec-record and kill-session) run it from
     * the same su, and the app cannot look into a root process itself.
     */
    val rootProgram: String? = null,
    /**
     * Directory the script's root processes write into, to be given back to [HandBack.reference]'s
     * owner once the engine ends. Kept apart from [stdinScript] so the script still ends in its
     * `exec` line while the runner routes it through exec-record; the runner wraps the result.
     */
    val handBack: HandBack? = null,
)

/** The directory to give back and the app directory whose owner and SELinux label it takes. */
internal data class HandBack(val directory: String, val reference: String)

/** Paths and host facts the launch builders need, all supplied by the caller. */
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
    /**
     * Host path of the su the app's PATH resolves to, or null when there is none. Root
     * managers put theirs in a PATH directory (Magisk under /system_ext/bin or /system/bin),
     * and the pty spawn uses execve, which does no PATH search of its own.
     */
    val suPath: String?,
    /**
     * The app process's own environment, handed to su specs as their whole environment.
     * KernelSU's su rebuilds PATH from what it inherits — with an empty environment it
     * ends up with only its own bin directory and every bare command name fails — so the
     * root shell must see the app's real PATH.
     */
    val environment: Map<String, String>,
    /** This app's identity as the Termux shell environment describes it (TERMUX_APP__* variables). */
    val termuxApp: TermuxAppInfo,
)

// The fake kernel identity is shared by PRoot's --kernel-release and the fake
// /proc/version so both tell the guest the same story.
internal const val FAKE_KERNEL_HOSTNAME = "localhost"
internal const val FAKE_KERNEL_RELEASE = "6.17.0-zerotermux"
internal const val FAKE_KERNEL_VERSION = "#1 SMP PREEMPT_DYNAMIC Fri, 10 Oct 2026 00:00:00 +0000"

/**
 * Feeds [spec]'s [LaunchSpec.stdinScript] to [process]'s standard input and flushes.
 * [closeAfter] ends the stream so the reader sees end of file once the script is
 * consumed; callers whose stdin carries more input afterwards (a plugin script's
 * request JSON) pass false and keep the pipe open. A process that already exited
 * gets no bytes — its exit status and error output describe the failure better
 * than a broken pipe does.
 */
internal fun Process.feedStdinScript(spec: LaunchSpec, closeAfter: Boolean = true) {
    val script = spec.stdinScript ?: return
    try {
        val out = outputStream
        out.write(script.toByteArray(StandardCharsets.UTF_8))
        out.flush()
        if (closeAfter) out.close()
    } catch (e: IOException) {
        // Same rationale as writeRequest: the dead process's own output is the report.
    }
}
