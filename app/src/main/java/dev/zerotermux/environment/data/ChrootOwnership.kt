package dev.zerotermux.environment.data

import dev.zerotermux.runtime.LaunchSpec
import dev.zerotermux.runtime.RuntimePaths
import dev.zerotermux.runtime.data.ChrootLaunch
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import org.json.JSONArray
import org.json.JSONObject

/**
 * The ownership exceptions a rootfs archive carries, recorded at unpack so a chroot
 * environment can restore real owners and special mode bits through su before it first
 * runs (doc/runtime.md). Everything not listed here is plain root:root with ordinary rwx
 * bits, which the bulk pass of the restore script rewrites on its own; the per-entry lines
 * only cover what differs — non-root owners and the setuid/setgid/sticky bits the unpacker
 * cannot express.
 */
internal object ChrootOwnership {

    /** `<envDir>/rootfs.owners.json` — the tar's non-default owners and special mode bits. */
    const val MANIFEST_NAME = "rootfs.owners.json"
    /** `<envDir>/.owners-restored` — written once the ownership restore has run. */
    const val RESTORED_NAME = ".owners-restored"
    /** `<envDir>/.restore-owners.sh` — the script the restore spec hands to su. */
    const val SCRIPT_NAME = ".restore-owners.sh"

    /** One unpacked entry whose tar owner or special mode bits differ from plain root:root rwx. */
    data class Entry(val path: String, val uid: Int, val gid: Int, val mode: Int)

    fun manifestJson(entries: List<Entry>): String {
        val array = JSONArray()
        entries.forEach { entry ->
            array.put(
                JSONObject()
                    .put("p", entry.path)
                    .put("u", entry.uid)
                    .put("g", entry.gid)
                    .put("m", entry.mode),
            )
        }
        return JSONObject().put("v", 1).put("e", array).toString()
    }

    /** The entries [manifestJson] wrote; throws on malformed JSON. */
    fun manifestEntries(json: String): List<Entry> {
        val array = JSONObject(json).getJSONArray("e")
        return (0 until array.length()).map { index ->
            val item = array.getJSONObject(index)
            Entry(
                path = item.getString("p"),
                uid = item.getInt("u"),
                gid = item.getInt("g"),
                mode = item.getInt("m"),
            )
        }
    }

    /** What [planRestore] produced: the script text plus the entries it refused to touch. */
    data class RestorePlan(val script: String, val dropped: List<Entry>)

    /** An entry that passed [checkEntry], with whether chmod may still touch it. */
    private class CheckedEntry(val entry: Entry, val chmodable: Boolean)

    /**
     * Plans the restore script for [rootfsDir] against the live filesystem. The script runs
     * as root on the host, and a rootfs session can plant absolute symlinks anywhere inside
     * it (`etc/mtab -> /proc/self/mounts`), so every entry is checked on disk before a line
     * is written: no ancestor may be a symlink — chown and chmod both resolve parents, and
     * one planted link would turn a guest path into a host path — the resolved path must
     * stay inside the resolved rootfs, and the file must still exist. Entries that fail
     * are dropped and reported so the caller can log them.
     *
     * Every chown carries `-h` (lchown): the bulk pass is a find that never follows
     * links, so it cannot enter symlinked directories, and a per-entry link gets its
     * own ownership changed without its target ever being touched. chmod has no
     * no-dereference form, so it only ever names a real file or directory — a link
     * entry keeps its chown but loses its chmod. chown clears the setuid/setgid
     * bits, so every per-entry chmod line comes after every chown line.
     *
     * The bulk pass prunes [ChrootLaunch.RURI_ENV_FILE]: ruri marks `.rurienv`
     * immutable, so chowning it fails with EPERM even as root, and a backup restore
     * can carry that file into a rootfs whose ownership was never restored. It is
     * already root:root by construction, so skipping it loses nothing. `-xdev` keeps
     * the pass off mounts on other filesystems — a /sdcard fuse bind a killed chroot
     * session left behind — but it cannot stop the mountpoint entry itself or
     * same-device binds (the zt.sh library dir sits on the same ext4), so the
     * script's own /proc/mounts guard is what keeps the pass off live mounts
     * entirely; unmountedSpec is the earlier, coarser refusal.
     *
     * Names reach chown through `xargs -0`, not `find -exec {} +`: toybox's `-exec +`
     * budgets only the `{}` names against ARG_MAX and flushes after the tipping name
     * lands, so every full batch can exceed the execve limit — `Argument list too
     * long`, exit 126, on any rootfs big enough to fill one (Ubuntu 24.04 does).
     * xargs budgets ARG_MAX minus the environment minus a 4 KiB margin and counts
     * the command's own arguments, flushing before the limit instead of after.
     * `pipefail` keeps a find that dies mid-scan from passing as a complete chown.
     *
     * A guest running as root can set the immutable bit on any file — seen on a
     * Debian rootfs where /etc/hostname carried it — and chown and chmod both fail
     * with EPERM on it even as root, which would strand the environment at
     * "ownership could not be restored" forever. The script therefore strips
     * immutable bits recursively before the first chmod, the same pass
     * [deleteCommand] runs before rm -rf; it is safe here because the mount guard
     * above has already proven nothing under the rootfs is mounted, and it is
     * guarded by `command -v chattr` so devices whose toybox lacks it fall back to
     * the honest chown failure instead of never running.
     *
     * The script opens by refusing to run while anything is mounted under the
     * rootfs. /proc/mounts records the same tree under every alias of the app
     * directory (/data/data, /data/user/0, /data_mirror), so the check matches
     * the shared path tail rather than the canonical prefix the unmountedSpec
     * guard uses. Without it the bulk chown writes into mounted filesystems:
     * a leftover /sdcard fuse bind whose daemon died fails the pass outright,
     * and same-device binds — plugin directories, the ztlib dir — would have
     * the host's own files rewritten to root. chmod 755 on the top directory
     * runs before the chown pass so a failure anywhere later cannot strand
     * the app outside its own rootfs.
     */
    fun planRestore(rootfsDir: File, entries: List<Entry>): RestorePlan {
        val root = runCatching { rootfsDir.canonicalFile }.getOrNull() ?: rootfsDir.absoluteFile
        val kept = mutableListOf<CheckedEntry>()
        val dropped = mutableListOf<Entry>()
        entries.forEach { entry ->
            val checked = checkEntry(rootfsDir, root, entry)
            if (checked != null) kept += checked else dropped += entry
        }
        return RestorePlan(
            script(
                rootfsDir.path,
                kept,
                ChrootLaunch.mountAnchor(root.path)?.let(ChrootLaunch::procMountsEscape),
            ),
            dropped,
        )
    }

    /**
     * The on-disk verdict for one manifest entry, or null when it must be dropped. The
     * final component is deliberately not resolved for the containment check: a symlink
     * entry is allowed (its chown is `-h`-safe and its chmod is skipped), while resolving
     * it would report the target's location instead of the link's own.
     */
    private fun checkEntry(rootfsDir: File, root: File, entry: Entry): CheckedEntry? {
        val rel = entry.path
        // A backslash is an ordinary filename character on Android — nothing resolves it as
        // a separator — so names like systemd's system-systemd\x2d*.slice pass like any other.
        if (rel.isEmpty() || rel.startsWith("/")) return null
        if (rel.split('/').any { it.isEmpty() || it == "." || it == ".." }) return null
        val file = File(rootfsDir, rel)
        var dir = file.parentFile
        while (dir != null && dir != rootfsDir) {
            if (Files.isSymbolicLink(dir.toPath())) return null
            dir = dir.parentFile
        }
        val parent = file.parentFile ?: return null
        val resolved = runCatching {
            parent.canonicalFile.resolve(file.name).toPath()
        }.getOrNull() ?: return null
        if (resolved == root.toPath() || !resolved.startsWith(root.toPath())) return null
        val path = file.toPath()
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return null
        val chmodable = Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) ||
            Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)
        return CheckedEntry(entry, chmodable)
    }

    private fun script(rootfs: String, kept: List<CheckedEntry>, mountAnchor: String?): String = buildString {
        append("set -e\n")
        append("set -o pipefail\n")
        if (mountAnchor != null) {
            append(
                "while read -r _mnt_dev mount _mnt_rest; do\n" +
                    "    case \"\$mount\" in\n" +
                    "        *\"/$mountAnchor\"|*\"/$mountAnchor/\"*)\n" +
                    "            printf '%s\\n' 'Mounts remain under the environment directory' >&2\n" +
                    "            exit 1 ;;\n" +
                    "    esac\n" +
                    "done < /proc/mounts || exit 1\n",
            )
        }
        // Immutable bits must go before the first chmod or chown: both fail with
        // EPERM on a flagged file even as root, and one flagged file would abort
        // the whole pass under `set -e`. Same contract as deleteCommand — a
        // missing chattr skips the pass and lets the real failure surface.
        append(
            "if command -v chattr >/dev/null 2>&1; then " +
                "chattr -i -R ${ChrootLaunch.shellQuote(rootfs)} " +
                "|| { echo 'cannot clear immutable flags; ownership restore aborted' >&2; exit 1; }; " +
                "fi\n",
        )
        // The unpacker creates the rootfs directory itself with app-private permissions, so
        // the bulk chown leaves a mode-700 top owned by root: the app could no longer read
        // its own environment and no guest user could traverse "/". Canonical 755 fixes both.
        // It runs before the chown pass: a failure later in the script must not strand the
        // app outside its own rootfs.
        append("chmod 755 ${ChrootLaunch.shellQuote(rootfs)}\n")
        append(
            "find ${ChrootLaunch.shellQuote(rootfs)} -xdev " +
                "-name ${ChrootLaunch.shellQuote(ChrootLaunch.RURI_ENV_FILE)} -prune " +
                "-o -print0 | xargs -0 -r chown -h 0:0\n",
        )
        kept.filter { it.entry.uid != 0 || it.entry.gid != 0 }.forEach { checked ->
            val entry = checked.entry
            append("chown -h ${entry.uid}:${entry.gid} ${ChrootLaunch.shellQuote("$rootfs/${entry.path}")}\n")
        }
        kept.filter { it.chmodable && it.entry.mode and 0b111_000_000_000 != 0 }
            .forEach { checked ->
                val entry = checked.entry
                append("chmod ${Integer.toOctalString(entry.mode)} ${ChrootLaunch.shellQuote("$rootfs/${entry.path}")}\n")
            }
    }

    /** su running `sh <scriptPath>` from stdin; null when the device has no su. */
    fun restoreSpec(paths: RuntimePaths, scriptPath: String, rootfs: String): LaunchSpec? =
        paths.suPath?.let {
            ChrootLaunch.unmountedSpec(paths, rootfs, "exec sh ${ChrootLaunch.shellQuote(scriptPath)}")
        }

    /**
     * `su` removing a directory that may hold root-owned files; null without su. Ruri
     * marks its `.rurienv` tracking file immutable, which even root's rm cannot remove, so
     * the pass first strips immutable bits — a guest running as root could have set them
     * on anything else too. A failed chattr aborts the script nonzero with its own
     * diagnostics intact: swallowing it let rm -rf half-delete the tree while immutable
     * files survived, leaving an environment that looked deleted but was not. Devices
     * whose toybox lacks chattr skip the pass — rm then fails honestly on real
     * immutable files instead of never being reached.
     */
    fun deleteSpec(paths: RuntimePaths, dirPath: String): LaunchSpec? =
        paths.suPath?.let {
            ChrootLaunch.unmountedSpec(paths, dirPath, deleteCommand(dirPath))
        }

    /** The shell [deleteSpec] hands su after its mount check: clear immutable bits, then remove. */
    internal fun deleteCommand(dirPath: String): String {
        val dir = ChrootLaunch.shellQuote(dirPath)
        return "if command -v chattr >/dev/null 2>&1; then " +
            "chattr -i -R $dir || { echo 'cannot clear immutable flags; delete aborted' >&2; exit 1; }; " +
            "fi; exec rm -rf $dir"
    }
}
