package dev.zerotermux.environment.data

import dev.zerotermux.runtime.LaunchSpec
import dev.zerotermux.runtime.RuntimePaths
import dev.zerotermux.runtime.data.ChrootLaunch
import dev.zerotermux.runtime.data.ZtRoot
import java.io.ByteArrayOutputStream
import java.io.File
import org.json.JSONArray
import org.json.JSONObject

/**
 * The ownership exceptions a rootfs archive carries, recorded at unpack so a chroot
 * environment can restore real owners and special mode bits through su before it first
 * runs (doc/runtime.md). Everything not listed here is plain root:root with ordinary rwx
 * bits, which the bulk `ztroot chown-tree` pass rewrites on its own; the manifest only
 * covers what differs — non-root owners and the setuid/setgid/sticky bits the unpacker
 * cannot express.
 */
internal object ChrootOwnership {

    /** `<envDir>/rootfs.owners.json` — the tar's non-default owners and special mode bits. */
    const val MANIFEST_NAME = "rootfs.owners.json"
    /** `<envDir>/.owners-restored` — written once the ownership restore has run. */
    const val RESTORED_NAME = ".owners-restored"
    /** `<envDir>/.restore-owners.list` — the manifest in the form `ztroot apply-manifest` reads. */
    const val LIST_NAME = ".restore-owners.list"
    /** `<envDir>/.restore-relink.list` — the link2symlink groups `ztroot relink` turns back into hard links. */
    const val RELINK_LIST_NAME = ".restore-relink.list"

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

    /**
     * The manifest in the form `ztroot apply-manifest` reads: four NUL-terminated fields
     * per entry — uid, gid and mode in decimal, then the path relative to the rootfs. The
     * program itself rejects what the old on-disk checks rejected (an ancestor that is a
     * symlink, a path outside the rootfs, a file that no longer exists): the restore runs
     * as root on the host, and a rootfs session can plant absolute symlinks anywhere inside
     * it (`etc/mtab -> /proc/self/mounts`), so the check has to happen where the change does.
     */
    fun manifestList(entries: List<Entry>): ByteArray {
        val out = ByteArrayOutputStream()
        for (entry in entries) {
            for (field in listOf(entry.uid.toString(), entry.gid.toString(), entry.mode.toString(), entry.path)) {
                out.write(field.toByteArray(Charsets.UTF_8))
                out.write(0)
            }
        }
        return out.toByteArray()
    }

    /**
     * su running the whole restore behind the mount guard, in the mount-master namespace
     * where ruri's mounts actually live — an app-side read could not see them (KernelSU):
     * one `chown-tree` pass makes everything root:root (the guard runs first, inside the
     * same process; `-xdev` stays off other filesystems, `.rurienv` is skipped because ruri
     * marks it immutable and it already is root:root, the top directory gets 755 first so a
     * failure later cannot strand the app outside its own rootfs, immutable bits a guest's
     * root set are cleared on the way), then `apply-manifest` gives the recorded exceptions
     * their owners and special mode bits, then `relink` (when [relinkList] is given) turns
     * link2symlink groups back into hard links — the only place link(2) is permitted under
     * /data is as root. Null when the device has no su.
     */
    fun restoreSpec(paths: RuntimePaths, rootfs: String, ownersList: File, relinkList: File?): LaunchSpec? {
        val commands = mutableListOf(
            ZtRoot.Command(
                "chown-tree",
                listOf(
                    rootfs, "--to", "0:0", "--xdev", "--skip", ChrootLaunch.RURI_ENV_FILE,
                    "--top-mode", "755",
                ),
                guards = listOf(rootfs),
            ),
            ZtRoot.Command("apply-manifest", listOf(rootfs, ownersList.absolutePath)),
        )
        if (relinkList != null) commands += ZtRoot.Command("relink", listOf(relinkList.absolutePath))
        return ZtRoot.spec(paths, *commands.toTypedArray())
    }

    /**
     * `su` removing a directory that may hold root-owned files; null without su. The mount
     * guard covers the whole [dirPath] — not only its rootfs/ — since the removal reaches
     * everything inside it, and runs in the same process in the mount-master namespace where
     * the mounts actually live. `rm-tree` also clears the immutable bits ruri and a guest's
     * root set, which even root's unlink cannot get past, and never leaves the filesystem
     * [dirPath] is on, so a mount the guard missed still cannot be emptied.
     */
    fun deleteSpec(paths: RuntimePaths, dirPath: String): LaunchSpec? =
        ZtRoot.spec(paths, ZtRoot.Command("rm-tree", listOf(dirPath), guards = listOf(dirPath)))
}
