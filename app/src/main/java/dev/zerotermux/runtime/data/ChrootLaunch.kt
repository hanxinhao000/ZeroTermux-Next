package dev.zerotermux.runtime.data

import dev.zerotermux.runtime.ChrootBind
import dev.zerotermux.runtime.ChrootOptions
import dev.zerotermux.runtime.ChrootTeardownStep
import dev.zerotermux.runtime.LaunchSpec
import dev.zerotermux.runtime.RuntimePaths
import java.io.File

/**
 * Launch arguments for ruri (https://github.com/RuriOSS/ruri), the
 * chroot (SU) runtime for distribution environments on rooted
 * devices. ruri ships as a static executable named libruri.so in the native
 * library directory and runs through su like the other engines — work reaches
 * the root shell on stdin, never through `-c`, which su implementations handle
 * differently.
 *
 * The packaged build disables libcap and libseccomp (the Android NDK has
 * neither), so ruri offers no capability or seccomp options and none are
 * emitted here; .rurienv tracking stays enabled so `ruri -U` can undo a
 * session.
 */
internal object ChrootLaunch {

    /** ruri's tracking file inside the container directory; immutable once a container ran. */
    const val RURI_ENV_FILE = ".rurienv"

    /** The marker `ruri -U` drops at the rootfs top level once the container is unmounted. */
    const val RURI_UMOUNTED_FILE = ".ruri_umounted"

    /**
     * su running `exec <libruri.so> <options> <rootfs> <program> <args>` — the command
     * arrives on stdin, where every mainstream su's argument-free shell reads it.
     * ruri clears the container environment itself and presets PATH, TMPDIR, SHELL,
     * TERM and LANG; the -e pairs then apply the same guest environment the
     * other rootfs engines get, so the container sees only those variables.
     * [workDir] is the guest working directory for -W; null leaves ruri's
     * default (/).
     */
    fun launch(
        paths: RuntimePaths,
        rootfs: String,
        options: ChrootOptions,
        program: String,
        args: List<String> = emptyList(),
        extraEnv: Map<String, String> = emptyMap(),
        workDir: String? = null,
    ): LaunchSpec {
        val argv = ruriArguments(rootfs, options, program, args, extraEnv, workDir)
        val command = shellJoin(listOf(ruriPath(paths)) + argv)
        return suSpec(paths, command, mountMaster = true)
    }

    /**
     * su running `libruri.so -U <rootfs>` on stdin — kills the container's
     * processes and unmounts its mounts — then removing the `.ruri_umounted`
     * marker ruri drops at the rootfs top level. The marker is root-owned and
     * the ownership-restored rootfs top level is not app-writable, so only
     * this root shell can unlink it; ruri's exit status stays the script's.
     */
    fun stop(paths: RuntimePaths, rootfs: String): LaunchSpec {
        val normalized = normalizeRootfs(rootfs)
        val command = shellJoin(listOf(ruriPath(paths), "-U", normalized))
        val marker = shellQuote("$normalized/$RURI_UMOUNTED_FILE")
        val script = "$command\n" +
            "s=\$?\n" +
            "rm -f $marker\n" +
            "exit \$s\n"
        return suScriptSpec(paths, script, mountMaster = true)
    }

    /**
     * The ordered steps that must run before a chroot environment's rootfs may
     * be deleted: [ChrootTeardownStep.Stop] first undoes the session's mounts,
     * then [ChrootTeardownStep.VerifyUnmounted] is the point where the caller
     * proves nothing is left — running [teardownProbeSpec] and, on residue,
     * [recoverSpec] before judging again. rm -rf follows a live bind mount and
     * has destroyed internal storage before (doc/runtime.md), so the caller
     * must not delete while the probe still reports state.
     */
    fun teardownSteps(paths: RuntimePaths, rootfs: String): List<ChrootTeardownStep> =
        listOf(
            ChrootTeardownStep.Stop(stop(paths, rootfs)),
            ChrootTeardownStep.VerifyUnmounted(normalizeRootfs(rootfs)),
        )

    /**
     * The verdict on whether [rootfs] is really clean after `ruri -U`: the
     * mount-master mount scan must come back empty AND `.rurienv` must be
     * gone — ruri deletes the file itself on a successful `-U`, so a surviving
     * one means the unmount never ran. A corrupt `.rurienv` stops `ruri -U`
     * before it touches anything (its k2v parser rejects the file and the
     * process exits nonzero), and ruri's own mount sweep only matches the
     * canonical spelling, so mounts recorded through the /data/user/0 or
     * /data_mirror aliases of the app directory survive it too. Exit status
     * is the verdict; the caller runs [recoverSpec] on failure and probes
     * again.
     */
    fun teardownProbeSpec(paths: RuntimePaths, rootfs: String): LaunchSpec {
        val info = shellQuote("${normalizeRootfs(rootfs)}/${RURI_ENV_FILE}")
        return unmountedSpec(paths, rootfs, "[ ! -f $info ]")
    }

    /**
     * su script that finishes what `ruri -U` could not, run in the
     * mount-master namespace like every other teardown call. It does ruri's
     * job by hand: kill every process rooted at the container directory —
     * the same `/proc/<pid>/root` realpath check ruri's own fallback uses,
     * since the cgroup path needs the container id the corrupt file cannot
     * provide — then detach every mount under it. The mount sweep matches
     * the same alias spellings [unmountedSpec] does and decodes /proc/mounts'
     * octal escapes before calling umount; fuse mounts detach without force,
     * the rest get lazy+force like ruri's MNT_DETACH|MNT_FORCE. Finally it
     * strips the immutable bit and removes `.rurienv` and the `.ruri_umounted`
     * marker. The caller judges the result by re-running [teardownProbeSpec],
     * never by this spec's exit status.
     */
    fun recoverSpec(paths: RuntimePaths, rootfs: String): LaunchSpec {
        val root = normalizeRootfs(rootfs)
        val mountPoint = procMountsEscape(root)
        val quoted = shellQuote(mountPoint)
        val fsPath = shellQuote(root)
        val anchorArms = mountAnchor(mountPoint)
            ?.let { "|*\"/$it\"|*\"/$it/\"*" }
            .orEmpty()
        val script = """
            for proc_root in /proc/[0-9]*/root; do
                target=$(readlink -f "${'$'}proc_root" 2>/dev/null) || continue
                [ "${'$'}target" = $fsPath ] || continue
                pid=${'$'}{proc_root%/root}
                kill -9 "${'$'}{pid#/proc/}" 2>/dev/null
            done
            sweep=0
            while [ "${'$'}sweep" -lt 8 ]; do
                found=
                while read -r _dev mnt fstype _rest; do
                    case "${'$'}mnt" in
                        $quoted|$quoted/*$anchorArms)
                            found=1
                            mp=$(printf '%bX' "${'$'}mnt")
                            mp=${'$'}{mp%?}
                            case "${'$'}fstype" in
                                fuse*) umount -l "${'$'}mp" 2>/dev/null ;;
                                *) umount -l -f "${'$'}mp" 2>/dev/null || umount -l "${'$'}mp" 2>/dev/null ;;
                            esac ;;
                    esac
                done < /proc/mounts
                [ -z "${'$'}found" ] && break
                sweep=$((sweep + 1))
            done
            chattr -i $fsPath/${RURI_ENV_FILE} 2>/dev/null
            rm -f $fsPath/${RURI_ENV_FILE} $fsPath/${RURI_UMOUNTED_FILE} 2>/dev/null || true
        """.trimIndent() + "\n"
        return suScriptSpec(paths, script, mountMaster = true)
    }

    /**
     * Whether [rootfs] still holds what only `ruri -U` can undo: the container's
     * tracking file — which ruri marks immutable, so even root's rm cannot remove
     * it — or mounts under it. The check keys on ruri's own state, not on which
     * runtime the environment record currently names: an environment switched
     * away from chroot keeps both until `ruri -U` runs. A missing directory or
     * a rootfs that never ran under ruri has nothing to tear down — and `ruri
     * -U` exits nonzero on a missing directory, so it must not be invoked there.
     * [mounts] is the caller's /proc/mounts text; null means unreadable and
     * counts as possibly mounted, the same verdict [mountsUnder] callers apply.
     */
    fun teardownNeeded(rootfs: String, mounts: String?): Boolean {
        val dir = File(rootfs)
        if (!dir.isDirectory) return false
        return File(dir, RURI_ENV_FILE).isFile ||
            mounts == null || mountsUnder(rootfs, mounts).isNotEmpty()
    }

    /**
     * The ruri command line as separate words, without the su wrapper and
     * without quoting: options first, then the rootfs, then the guest
     * program and its arguments — ruri treats everything after the first
     * non-option argument as the container directory.
     */
    fun ruriArguments(
        rootfs: String,
        options: ChrootOptions,
        program: String,
        args: List<String>,
        extraEnv: Map<String, String>,
        workDir: String? = null,
    ): List<String> {
        val normalized = normalizeRootfs(rootfs)
        val argv = mutableListOf<String>()
        if (options.unshare) argv += "-u"
        if (options.readOnlyRootfs) argv += "-R"
        options.hostname?.let { hostname ->
            require(options.unshare) {
                "hostname needs unshare: ruri applies -t inside the UTS namespace only"
            }
            require(hostname.isNotBlank()) { "hostname must not be blank" }
            argv += listOf("-t", hostname)
        }
        for (flag in cgroupOffFlags(options)) {
            argv += listOf("--set-flag", flag)
        }
        // ruri's /dev/tty defaults to a symlink at /dev/null, which opens
        // fine but is no terminal: shells then report "can't access tty"
        // and lose job control. The node lets them reach the session's
        // controlling terminal — the pty slave every launch already has.
        argv += listOf("--set-flag", "dev_nodes=+tty")
        options.memoryLimitMb?.let {
            require(it > 0) { "memoryLimitMb must be positive: $it" }
            argv += listOf("-l", "memory=${it}M")
        }
        options.cpuPercent?.let {
            require(it in 1..100) { "cpuPercent must be in 1..100: $it" }
            argv += listOf("-l", "cpupercent=$it")
        }
        for (bind in binds(options)) {
            require(bind.hostPath.startsWith("/")) {
                "bind host path must be absolute: ${bind.hostPath}"
            }
            require(bind.guestPath.startsWith("/") && bind.guestPath != "/") {
                "bind guest path must be absolute inside the container: ${bind.guestPath}"
            }
            // BIND: forces bind semantics; without it a regular file source
            // is first probed as a disk image (losetup) before falling back.
            argv += if (bind.readOnly) "-M" else "-m"
            argv += listOf("BIND:${bind.hostPath}", bind.guestPath)
        }
        if (options.dnsServers.isNotEmpty()) {
            options.dnsServers.forEach(::requireDnsServer)
            argv += listOf("-m", "BIND:${resolvConfPath(normalized)}", "/etc/resolv.conf")
        }
        for ((key, value) in rootfsGuestEnv(true, extraEnv)) {
            // .rurienv records env as flat k2v3 array elements with no
            // escaping: an empty element, or one holding '"', ']' or '\',
            // makes ruri reject the whole file and exit before mounting —
            // leaving mounts and an immutable .rurienv behind. A pair ruri
            // cannot represent stays unset rather than bricking the env.
            if (!ruriEnvRepresentable(key) || !ruriEnvRepresentable(value)) continue
            argv += listOf("-e", key, value)
        }
        if (workDir != null) {
            require(workDir.startsWith("/")) {
                "workDir must be an absolute guest path: $workDir"
            }
            argv += listOf("-W", workDir)
        }
        argv += normalized
        argv += program
        argv += args
        return argv
    }

    /**
     * Mount points from /proc/mounts text that are [rootfs] itself or inside
     * it, with kernel octal escapes resolved. The caller must not delete the
     * rootfs while this returns non-empty: rm -rf follows a live bind mount
     * and deletes the mounted filesystem's contents — another project lost
     * its whole internal storage to exactly that (doc/runtime.md). [rootfs]
     * must be the canonical absolute path, since /proc/mounts shows resolved
     * paths.
     *
     * The same mount also propagates under every alias of the app directory —
     * /data/data, /data/user/0 and /data_mirror spellings all appear — so a
     * canonical-prefix compare alone misses most of the table. A field also
     * counts when it ends with or contains the path's [mountAnchor] tail,
     * which every spelling shares.
     */
    fun mountsUnder(rootfs: String, mountsText: String): List<String> {
        val root = normalizeRootfs(rootfs)
        val prefix = "$root/"
        val anchor = mountAnchor(root)?.let { "/$it" }
        return mountsText.lineSequence()
            .mapNotNull { line ->
                val fields = line.trim().split(WHITESPACE)
                if (fields.size < 2) null else unescapeMountPoint(fields[1])
            }
            .filter {
                it == root || it.startsWith(prefix) ||
                    (anchor != null && (it.endsWith(anchor) || it.contains("$anchor/")))
            }
            .toList()
    }

    /**
     * The trailing components that identify a path under every spelling
     * /proc/mounts may record it with: mount propagation duplicates entries
     * through the aliases above the package directory, and only the tail below
     * them is common to all spellings. Null when the path has no usable tail.
     */
    fun mountAnchor(path: String): String? {
        val parts = path.split('/').filter { it.isNotEmpty() }
        return if (parts.size < 2) null else parts.takeLast(MOUNT_ANCHOR_PARTS).joinToString("/")
    }

    /**
     * Host file bound over /etc/resolv.conf when [ChrootOptions.dnsServers]
     * is set; the caller writes [resolvConfContent] there before launch. It
     * sits next to the rootfs so removing the environment removes it too.
     */
    fun resolvConfPath(rootfs: String): String =
        "${normalizeRootfs(rootfs).substringBeforeLast('/')}/resolv.conf"

    /** Content for the file [resolvConfPath] points at: one nameserver line per server. */
    fun resolvConfContent(dnsServers: List<String>): String {
        require(dnsServers.isNotEmpty()) { "dnsServers must not be empty" }
        dnsServers.forEach(::requireDnsServer)
        return dnsServers.joinToString("") { "nameserver $it\n" }
    }

    /**
     * `su` reading [script] — shell commands ending in a newline — from stdin.
     * With [mountMaster] the spec asks su for the global mount namespace
     * (`--mount-master`, supported by Magisk, KernelSU and APatch's apd): ruri's
     * binds then outlive the app process, and `ruri -U` sees them from any
     * later process. Without it the mounts live and die with the app's own
     * namespace. The spec's whole environment is the app's own: KernelSU's
     * su rebuilds PATH from what it inherits (an empty environment leaves it
     * only /data/adb/ksu/bin, where `sh`, `chown`, `tar` and friends do not
     * exist), and `-c` is deliberately avoided because su implementations
     * disagree on it.
     */
    fun suScriptSpec(paths: RuntimePaths, script: String, mountMaster: Boolean = false): LaunchSpec =
        LaunchSpec(
            requireNotNull(paths.suPath) { "no su on PATH" },
            if (mountMaster) listOf("--mount-master") else emptyList(),
            paths.environment,
            paths.filesDir,
            stdinScript = script,
        )

    /**
     * `su` running one shell [command] — already shell-quoted by the caller — as
     * `exec <command>` on stdin, so the root shell's exit status is the command's.
     * Also used by ownership scripts.
     */
    fun suSpec(paths: RuntimePaths, command: String, mountMaster: Boolean = false): LaunchSpec =
        suScriptSpec(paths, "exec $command\n", mountMaster)

    /**
     * Check the same mount namespace used by ruri before touching a root-owned tree.
     * Besides the canonical spelling, mount fields recorded through the
     * /data/user/0 or /data_mirror aliases of the app directory are refused via
     * the shared [mountAnchor] tail — they are the same mounts.
     */
    fun unmountedSpec(paths: RuntimePaths, directory: String, command: String): LaunchSpec {
        val mountPoint = procMountsEscape(normalizeRootfs(directory))
        val quoted = shellQuote(mountPoint)
        val anchorArms = mountAnchor(mountPoint)
            ?.let { "|*\"/$it\"|*\"/$it/\"*" }
            .orEmpty()
        val script = """
            while read -r device mount rest; do
                case "${'$'}mount" in
                    $quoted|$quoted/*$anchorArms)
                        printf '%s\n' 'Mounts remain under the environment directory' >&2
                        exit 1 ;;
                esac
            done < /proc/mounts || exit 1
            $command
        """.trimIndent() + "\n"
        return suScriptSpec(paths, script, mountMaster = true)
    }

    /**
     * The `no_*_cgroup` feature flags for the controllers [options] leaves
     * unlimited. ruri joins every cgroup controller it detects even when no
     * limit is configured, and on Android the v1 mounts under /dev make
     * detection succeed while the attach itself fails — one warning per
     * launch. The app exposes only memory and cpupercent limits, so the
     * other controllers are always off and those two follow their options.
     * The blanket `no_cgroup` flag is not an option: with unshare ruri
     * replaces the per-controller setup with setup_cgroup2, which exits the
     * process when /sys/fs/cgroup is not a writable cgroup2.
     */
    private fun cgroupOffFlags(options: ChrootOptions): List<String> {
        val flags = mutableListOf(
            "no_cpuset_cgroup",
            "no_pids_cgroup",
            "no_io_cgroup",
            "no_freezer_cgroup",
        )
        if (options.memoryLimitMb == null) flags += "no_memory_cgroup"
        if (options.cpuPercent == null) flags += "no_cpupercent_cgroup"
        return flags
    }

    private fun ruriPath(paths: RuntimePaths) = "${paths.nativeLibraryDir}/libruri.so"

    private fun ruriEnvRepresentable(text: String): Boolean =
        text.isNotEmpty() && text.none { it == '"' || it == '\\' || it == ']' }

    private fun normalizeRootfs(rootfs: String): String {
        require(rootfs.startsWith("/")) { "rootfs must be an absolute path: $rootfs" }
        val trimmed = rootfs.trimEnd('/')
        require(trimmed.isNotEmpty()) { "rootfs must not be /: $rootfs" }
        // /proc/mounts and ruri's own tracking both record resolved paths; the stored path may
        // reach the same directory through a symlink (/data/user/0/<pkg> -> /data/data/<pkg>),
        // so every consumer compares canonical paths.
        return runCatching { File(trimmed).canonicalPath }.getOrDefault(trimmed)
    }

    private fun binds(options: ChrootOptions): List<ChrootBind> {
        val result = options.extraBinds.toMutableList()
        if (options.bindSharedStorage) {
            result += ChrootBind("/sdcard", options.sharedStorageMountPoint)
        }
        return result
    }

    private fun requireDnsServer(server: String) {
        // resolv.conf is line-based; a token with whitespace could smuggle in
        // extra directives, so only a single non-blank token is accepted.
        require(server.isNotBlank() && server.none { it.isWhitespace() }) {
            "DNS server must be a single token: '$server'"
        }
    }

    private val WHITESPACE = Regex("\\s+")
    private val OCTAL_ESCAPE = Regex("\\\\([0-7]{3})")
    private const val MOUNT_ANCHOR_PARTS = 4

    /** /proc/mounts escapes space, tab, newline and backslash as \NNN octal. */
    fun procMountsEscape(path: String): String =
        path.replace("\\", "\\134").replace(" ", "\\040")
            .replace("\t", "\\011").replace("\n", "\\012")

    /** Resolves the \NNN octal escapes [procMountsEscape] describes. */
    private fun unescapeMountPoint(field: String): String =
        OCTAL_ESCAPE.replace(field) { match ->
            match.groupValues[1].toInt(8).toChar().toString()
        }

    private val SAFE_SHELL_ARG = Regex("[A-Za-z0-9_@%+=:,./-]+")

    /** POSIX single-quote escaping: safe characters pass through, the rest is wrapped in '…'. */
    fun shellQuote(arg: String): String =
        if (SAFE_SHELL_ARG.matches(arg)) {
            arg
        } else {
            "'" + arg.replace("'", "'\\''") + "'"
        }

    private fun shellJoin(args: List<String>) = args.joinToString(" ") { shellQuote(it) }
}
