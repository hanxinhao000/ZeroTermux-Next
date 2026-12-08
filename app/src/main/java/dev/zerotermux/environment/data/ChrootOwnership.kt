package dev.zerotermux.environment.data

import dev.zerotermux.runtime.LaunchSpec
import dev.zerotermux.runtime.RuntimePaths
import dev.zerotermux.runtime.data.ChrootLaunch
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

    /**
     * The restore script for [rootfs]: a bulk `chown -R 0:0` first — safe because unpack
     * only ever writes links whose targets stay inside the root — then the recorded
     * exceptions. chown clears the setuid/setgid bits, so every chmod line comes after
     * every chown line.
     */
    fun restoreScript(rootfs: String, entries: List<Entry>): String = buildString {
        append("set -e\n")
        append("chown -R 0:0 ${ChrootLaunch.shellQuote(rootfs)}\n")
        entries.filter { it.uid != 0 || it.gid != 0 }.forEach { entry ->
            append("chown ${entry.uid}:${entry.gid} ${ChrootLaunch.shellQuote("$rootfs/${entry.path}")}\n")
        }
        entries.filter { it.mode and 0b111_000_000_000 != 0 }.forEach { entry ->
            append("chmod ${Integer.toOctalString(entry.mode)} ${ChrootLaunch.shellQuote("$rootfs/${entry.path}")}\n")
        }
    }

    /** `su -c 'sh <script>'` running [scriptPath]; null when the device has no su. */
    fun restoreSpec(paths: RuntimePaths, scriptPath: String): LaunchSpec? =
        paths.suPath?.let {
            ChrootLaunch.suSpec(paths, "sh ${ChrootLaunch.shellQuote(scriptPath)}")
        }

    /** `su -c 'rm -rf <dir>'` for a directory that may hold root-owned files; null without su. */
    fun deleteSpec(paths: RuntimePaths, dirPath: String): LaunchSpec? =
        paths.suPath?.let {
            ChrootLaunch.suSpec(paths, "rm -rf ${ChrootLaunch.shellQuote(dirPath)}")
        }
}
