package dev.zerotermux.runtime.data

import dev.zerotermux.runtime.ChrootBind
import dev.zerotermux.runtime.FAKE_KERNEL_HOSTNAME
import dev.zerotermux.runtime.FAKE_KERNEL_RELEASE
import dev.zerotermux.runtime.FAKE_KERNEL_VERSION
import dev.zerotermux.runtime.LaunchSpec
import dev.zerotermux.runtime.RuntimePaths
import dev.zerotermux.runtime.TERMUX_FILES
import dev.zerotermux.runtime.TERMUX_PREFIX

internal const val TERMUX_HOME = "/data/data/com.termux/files/home"
internal const val TERMUX_CACHE = "/data/data/com.termux/cache"

/** The uname machine field the guest sees; the app only builds arm64. */
private const val GUEST_MACHINE = "aarch64"

/** Launch arguments for termux/proot, following the tested tx/dx scripts (doc/runtime.md, Runtime engine). */
internal object ProotLaunch {

    /**
     * Termux environment: the official prefix is used as is, and PRoot binds the
     * environment's files/ onto the com.termux files directory the packages
     * expect, and the package cache onto the com.termux cache. Several Termux
     * environments run side by side without sharing files. [program] is a guest
     * path inside the bound prefix. Android su paths are always passed through to
     * the kernel (see [suPassthroughPaths]). [suPath] defaults to a fresh lookup per
     * launch because su availability changes while the app runs (see [findSuPath]).
     */
    fun termuxLaunch(
        paths: RuntimePaths,
        termuxDir: String,
        program: String,
        args: List<String>,
        extraEnv: Map<String, String> = emptyMap(),
        binds: List<ChrootBind> = emptyList(),
        suPath: String? = findSuPath(),
        /** PRoot's variables that send the session's su through [TermuxSu]'s launcher script. */
        suLauncher: Map<String, String> = emptyMap(),
        /** The guest directory the program starts in. */
        workDir: String = TERMUX_HOME,
    ): LaunchSpec {
        require(termuxDir.startsWith("/")) {
            "termuxDir must be an absolute host path: $termuxDir"
        }
        require(workDir.startsWith("/")) { "workDir must be an absolute guest path: $workDir" }
        val guestEnv = linkedMapOf(
            "HOME" to TERMUX_HOME,
            "PREFIX" to TERMUX_PREFIX,
            "TMPDIR" to "$TERMUX_PREFIX/tmp",
            "PATH" to "$TERMUX_PREFIX/bin",
            "LANG" to "en_US.UTF-8",
            "TERM" to "xterm-256color",
            "ANDROID_ROOT" to "/system",
            "ANDROID_DATA" to "/data",
        )
        guestEnv.putAll(extraEnv)

        // The environment's files directory is the guest's, whole: usr, home and apps are plain
        // directories in it, so what removes and recreates one (termux-restore) works. The
        // environment directory's own state stays outside it. The files directory comes before
        // the binds the caller adds beneath it.
        val allBinds = listOf(
            ChrootBind("$termuxDir/files", TERMUX_FILES),
            ChrootBind("$termuxDir/tcache", TERMUX_CACHE),
        ) + binds
        val argv = mutableListOf("--kill-on-exit")
        for (bind in allBinds) {
            require(bind.hostPath.startsWith("/")) {
                "bind host path must be absolute: ${bind.hostPath}"
            }
            require(bind.guestPath.startsWith("/") && bind.guestPath != "/") {
                "bind guest path must be absolute: ${bind.guestPath}"
            }
            argv += "-b"
            argv += "${bind.hostPath}:${bind.guestPath}"
        }
        argv += "-w"
        argv += workDir
        argv += "$TERMUX_PREFIX/bin/env"
        argv += "-i"
        argv += guestEnv.map { "${it.key}=${it.value}" }
        argv += program
        argv += args
        return LaunchSpec(
            prootExecutable(paths),
            argv,
            prootEnvironment(paths, suPassthroughPaths(suPath)) + suLauncher,
            paths.filesDir,
            directoryBinds = allBinds,
        )
    }

    /**
     * Rootfs environment: the rootfs is the guest root. Fake root, hardlink and
     * SysV IPC emulation follow proot-distro's session command; the /proc files
     * Android denies are covered by [FakeProcFiles] written to its sysdata dir.
     * [program] is a guest path inside the rootfs. [binds] adds host directories
     * the caller wants visible inside; PRoot has no read-only bind, so
     * [ChrootBind.readOnly] mounts read-write. [workDir] is the guest working
     * directory for -w; null keeps the fakeRoot-derived default (/root or /).
     */
    fun rootfsLaunch(
        paths: RuntimePaths,
        rootfs: String,
        program: String,
        args: List<String>,
        extraEnv: Map<String, String> = emptyMap(),
        fakeRoot: Boolean,
        binds: List<ChrootBind> = emptyList(),
        workDir: String? = null,
    ): LaunchSpec {
        require(workDir == null || workDir.startsWith("/")) {
            "workDir must be an absolute guest path: $workDir"
        }
        val argv = mutableListOf(
            "--kill-on-exit",
            "--link2symlink",
            "--sysvipc",
            kernelReleaseArg(),
            "-L",
        )
        if (fakeRoot) argv += "-0"
        argv += "-r"
        argv += rootfs
        argv += listOf(
            "-b", "/dev",
            "-b", "/proc",
            "-b", "/sys",
            "-b", "/dev/urandom:/dev/random",
            "-b", "/proc/self/fd:/dev/fd",
            "-b", "/proc/self/fd/0:/dev/stdin",
            "-b", "/proc/self/fd/1:/dev/stdout",
            "-b", "/proc/self/fd/2:/dev/stderr",
            "-b", "$rootfs/tmp:/dev/shm",
        )
        argv += FakeProcFiles.binds(FakeProcFiles.sysdataDir(rootfs))
        for (bind in binds) {
            require(bind.hostPath.startsWith("/")) {
                "bind host path must be absolute: ${bind.hostPath}"
            }
            require(bind.guestPath.startsWith("/") && bind.guestPath != "/") {
                "bind guest path must be absolute inside the rootfs: ${bind.guestPath}"
            }
            // PRoot has no read-only bind; readOnly mounts read-write.
            argv += "-b"
            argv += "${bind.hostPath}:${bind.guestPath}"
        }
        argv += "-w"
        argv += workDir ?: if (fakeRoot) "/root" else "/"
        argv += "/usr/bin/env"
        argv += "-i"
        argv += rootfsGuestEnv(fakeRoot, extraEnv).map { "${it.key}=${it.value}" }
        argv += program
        argv += args
        return LaunchSpec(prootExecutable(paths), argv, prootEnvironment(paths), paths.filesDir)
    }

    private fun prootExecutable(paths: RuntimePaths) = "${paths.nativeLibraryDir}/libproot.so"

    /**
     * PRoot's own environment. [suPassthroughPaths] is set only for Termux sessions: the
     * kernel's execve hook (KernelSU and similar) is the only way to run those Android su
     * wrappers, while rootfs environments keep their rootfs path translation.
     */
    private fun prootEnvironment(
        paths: RuntimePaths,
        suPassthroughPaths: List<String> = emptyList(),
    ): Map<String, String> {
        val env = linkedMapOf(
            "LD_LIBRARY_PATH" to paths.nativeLibraryDir,
            "PROOT_LOADER" to "${paths.nativeLibraryDir}/libproot_loader.so",
            "PROOT_TMP_DIR" to paths.prootTempDir,
        )
        if (suPassthroughPaths.isNotEmpty()) {
            env[PROOT_PASSTHROUGH_EXEC] = suPassthroughPaths.joinToString(":")
        }
        return env
    }

    /** The utsname tuple proot parses: \sysname\nodename\release\version\machine\domainname\hwcap\. */
    private fun kernelReleaseArg() =
        "--kernel-release=\\Linux\\$FAKE_KERNEL_HOSTNAME\\$FAKE_KERNEL_RELEASE\\$FAKE_KERNEL_VERSION\\$GUEST_MACHINE\\localdomain\\-1\\"
}

/** Guest environment shared by both rootfs engines (PRoot's env -i, chroot-ng's -E). */
internal fun rootfsGuestEnv(fakeRoot: Boolean, extraEnv: Map<String, String>): Map<String, String> {
    val env = linkedMapOf<String, String>()
    env["HOME"] = if (fakeRoot) "/root" else "/"
    if (fakeRoot) env["USER"] = "root"
    env["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
    env["TERM"] = "xterm-256color"
    env["LANG"] = "C.UTF-8"
    env.putAll(extraEnv)
    return env
}
