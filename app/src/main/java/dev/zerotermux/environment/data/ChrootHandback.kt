package dev.zerotermux.environment.data

import dev.zerotermux.runtime.LaunchSpec
import dev.zerotermux.runtime.RuntimePaths
import dev.zerotermux.runtime.data.ZtRoot

/**
 * The ownership handback a chroot environment needs before it may run as PRoot or
 * chroot-ng again (doc/runtime.md). Chroot's first start gave every file its recorded
 * owner — mostly root — which the app can then neither read nor write, so leaving
 * chroot walks the whole rootfs through su and makes the app the owner again, with
 * enough owner permission bits to keep working under the unprivileged runtimes.
 *
 * The walk is `ztroot chown-tree`, which runs as root on the host like the restore and
 * so follows the same rules: it names no guest-controlled path, never follows symlinks
 * (a link is re-owned itself), and changes each file through a descriptor it opened with
 * O_NOFOLLOW. `--xdev` keeps the pass off mounts on other filesystems — a /sdcard fuse
 * bind a killed chroot session left behind — while same-device binds (the zt.sh library
 * dir) are app-owned already, so chowning them to the app changes nothing; the mount
 * guard in the same process is what keeps it off live bind mounts entirely.
 */
internal object ChrootHandback {

    /**
     * su re-owning [rootfs] to [uid]:[gid] — the app's own ids — behind the mount guard;
     * null without su. Immutable bits go first, per entry: ruri marks `.rurienv` immutable
     * and a guest running as root could have flagged anything else, and chown would die
     * EPERM on those. On regular files chown clears S_ISUID/S_ISGID even as root, while
     * directory bits (setgid, sticky) survive the pass; neither matters under app
     * ownership, and the next chroot start rewrites the recorded owners and bits from
     * `rootfs.owners.json` anyway. Adding `u+rwx` to directories and `u+rw` to regular
     * files only adds owner bits — group, other and the remaining special bits stay —
     * which is exactly what the app needs to enter, read and write its own tree.
     */
    fun handbackSpec(paths: RuntimePaths, rootfs: String, uid: Int, gid: Int): LaunchSpec? =
        ZtRoot.spec(
            paths,
            ZtRoot.Command(
                "chown-tree",
                listOf(rootfs, "--to", "$uid:$gid", "--xdev", "--add-dir-mode", "700", "--add-file-mode", "600"),
                guards = listOf(rootfs),
            ),
        )
}
