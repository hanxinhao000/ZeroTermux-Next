package io.zerotermux.next.runtime.data

import io.zerotermux.next.runtime.ChrootBind
import io.zerotermux.next.runtime.LaunchSpec
import io.zerotermux.next.runtime.RuntimePaths

/** Launch arguments for fake-chroot-ng (chroot-ng), per its --help (v1.6.0). */
internal object ChrootNgLaunch {

    /**
     * chroot-ng synthesizes /dev and /proc itself, so unlike PRoot only /sys and
     * the urandom stand-in for the possibly restricted /dev/random are bound.
     * The guest gets just the -E variables (plus an inherited TERM/COLORTERM);
     * TMPDIR on the host side must be the private 0700 directory, or there is
     * nowhere for its /dev/shm stand-in and private /proc views.
     * [program] is a guest path inside the rootfs. [binds] adds host paths the
     * caller wants visible inside; a ":ro" suffix mounts [ChrootBind.readOnly]
     * ones read-only. [workDir] is the guest working directory for -w; null
     * keeps the fakeRoot-derived default (/root or /).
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
        val argv = mutableListOf<String>()
        if (fakeRoot) argv += "-u"
        argv += "-l"
        argv += listOf("-b", "/sys:/sys", "-b", "/dev/urandom:/dev/random")
        for (bind in binds) {
            require(bind.hostPath.startsWith("/")) {
                "bind host path must be absolute: ${bind.hostPath}"
            }
            require(bind.guestPath.startsWith("/") && bind.guestPath != "/") {
                "bind guest path must be absolute inside the rootfs: ${bind.guestPath}"
            }
            argv += "-b"
            argv += "${bind.hostPath}:${bind.guestPath}" + if (bind.readOnly) ":ro" else ""
        }
        for ((key, value) in rootfsGuestEnv(fakeRoot, extraEnv)) {
            argv += "-E"
            argv += "$key=$value"
        }
        argv += "-w"
        argv += workDir ?: if (fakeRoot) "/root" else "/"
        argv += rootfs
        argv += program
        argv += args
        return LaunchSpec(
            executable = "${paths.nativeLibraryDir}/libchrootng.so",
            arguments = argv,
            environment = mapOf("TMPDIR" to paths.chrootNgTempDir),
            workingDirectory = paths.filesDir,
        )
    }
}
