package dev.zerotermux.environment.data

import dev.zerotermux.runtime.LaunchSpec
import dev.zerotermux.runtime.RuntimePaths
import dev.zerotermux.runtime.data.ChrootLaunch

/**
 * The ownership handback a chroot environment needs before it may run as PRoot or
 * chroot-ng again (doc/runtime.md). Chroot's first start gave every file its recorded
 * owner — mostly root — which the app can then neither read nor write, so leaving
 * chroot walks the whole rootfs through su and makes the app the owner again, with
 * enough owner permission bits to keep working under the unprivileged runtimes.
 *
 * The script runs as root on the host like `.restore-owners.sh`, so it follows the
 * same rules: it names no guest-controlled path — find discovers entries itself and
 * never follows symlinks, every chown carries `-h` so a link is chowned rather than
 * followed, and chmod only ever reaches `-type f`/`-type d` entries, which exclude
 * links by construction. `-xdev` keeps the pass off mounts on other filesystems — a
 * /sdcard fuse bind a killed chroot session left behind — while same-device binds
 * (the zt.sh library dir) are app-owned already, so chowning them to the app changes
 * nothing; the unmountedSpec check that precedes this script is what keeps it off
 * live bind mounts entirely.
 */
internal object ChrootHandback {

    /** `<envDir>/.handback-owners.sh` — the script the handoff spec hands to su. */
    const val SCRIPT_NAME = ".handback-owners.sh"

    /**
     * The handback script for [rootfs] owned by [uid]:[gid] — the app's own ids.
     * Immutable bits go first: ruri marks `.rurienv` immutable and a guest running as
     * root could have flagged anything else, and chown would die EPERM on those. A
     * missing chattr or a file that stays immutable fails the chown below honestly
     * instead of being skipped. On regular files chown clears S_ISUID/S_ISGID even
     * as root — verified on device — while directory bits (setgid, sticky) survive
     * the pass; neither matters under app ownership, and the next chroot start
     * rewrites the recorded owners and bits from `rootfs.owners.json` anyway.
     * `u+rwx` on directories and `u+rw` on files only add owner bits — group, other
     * and the special bits that remain stay — which is exactly what the app needs
     * to enter, read and write its own tree.
     */
    fun script(rootfs: String, uid: Int, gid: Int): String = buildString {
        append("set -e\n")
        append("set -o pipefail\n")
        append("chattr -i -R ${ChrootLaunch.shellQuote(rootfs)} 2>/dev/null || true\n")
        append(
            "find ${ChrootLaunch.shellQuote(rootfs)} -xdev -print0 | " +
                "xargs -0 -r chown -h $uid:$gid\n",
        )
        append(
            "find ${ChrootLaunch.shellQuote(rootfs)} -xdev -type d -print0 | " +
                "xargs -0 -r chmod u+rwx\n",
        )
        append(
            "find ${ChrootLaunch.shellQuote(rootfs)} -xdev -type f -print0 | " +
                "xargs -0 -r chmod u+rw\n",
        )
    }

    /** su running `sh <scriptPath>` under the same mount guard the restore uses; null without su. */
    fun handbackSpec(paths: RuntimePaths, scriptPath: String, rootfs: String): LaunchSpec? =
        paths.suPath?.let {
            ChrootLaunch.unmountedSpec(paths, rootfs, "exec sh ${ChrootLaunch.shellQuote(scriptPath)}")
        }
}
