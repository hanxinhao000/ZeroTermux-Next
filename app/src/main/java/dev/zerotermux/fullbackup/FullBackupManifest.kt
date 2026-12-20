package dev.zerotermux.fullbackup

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * The first entry of every package. It carries what the confirmation dialog shows and what the
 * restore needs before it writes a byte: how much space the data takes, and which subtrees were
 * read through root and so must be written back through root.
 */
internal data class FullBackupManifest(
    val packageName: String,
    /** Owner of the app's own files when the package was written; files owned by anyone else were read through su. */
    val appUid: Int,
    val appVersion: String,
    val createdAt: String,
    val contents: FullBackupContents,
    /** Bytes of file content under [FullBackupLayout.DATA]. */
    val dataBytes: Long,
    /** Bytes of file content under [FullBackupLayout.EXTERNAL]. */
    val externalBytes: Long,
    /** Archive paths (under `data/`) of the subtrees read through su, each restored through su. */
    val suRoots: List<String>,
    /** Whether `.zt/secrets.json` follows with the Keystore-sealed data in the clear. */
    val hasSecrets: Boolean,
) {
    fun toJson(): ByteArray =
        JSONObject()
            .put("format", FORMAT)
            .put("packageName", packageName)
            .put("appUid", appUid)
            .put("appVersion", appVersion)
            .put("createdAt", createdAt)
            .put("environments", contents.environments)
            .put("plugins", contents.plugins)
            .put("sshHosts", contents.sshHosts)
            .put("sshKeys", contents.sshKeys)
            .put("dataBytes", dataBytes)
            .put("externalBytes", externalBytes)
            .put("suRoots", JSONArray(suRoots))
            .put("hasSecrets", hasSecrets)
            .toString()
            .toByteArray(Charsets.UTF_8)

    companion object {
        const val FORMAT = "zerotermux-full-backup-manifest"

        fun parse(json: ByteArray): FullBackupManifest {
            val obj = try {
                JSONObject(String(json, Charsets.UTF_8))
            } catch (e: JSONException) {
                throw FullBackupException(FullBackupFailure.Damaged, "the package manifest is not readable", cause = e)
            }
            if (obj.optString("format") != FORMAT) {
                throw FullBackupException(FullBackupFailure.Damaged, "the package manifest has an unknown format")
            }
            val roots = obj.optJSONArray("suRoots") ?: JSONArray()
            val suRoots = (0 until roots.length()).map { roots.optString(it) }
            suRoots.forEach { root ->
                FullBackupPaths.requireSafe(root)
                if (!root.startsWith(FullBackupLayout.DATA)) {
                    throw FullBackupException(FullBackupFailure.Damaged, "a root-owned subtree is outside the data directory")
                }
            }
            val dataBytes = obj.optLong("dataBytes", -1)
            val externalBytes = obj.optLong("externalBytes", -1)
            if (dataBytes < 0 || externalBytes < 0) {
                throw FullBackupException(FullBackupFailure.Damaged, "the package manifest has no sizes")
            }
            return FullBackupManifest(
                packageName = obj.optString("packageName"),
                appUid = obj.optInt("appUid", -1),
                appVersion = obj.optString("appVersion"),
                createdAt = obj.optString("createdAt"),
                contents = FullBackupContents(
                    environments = obj.optInt("environments"),
                    plugins = obj.optInt("plugins"),
                    sshHosts = obj.optInt("sshHosts"),
                    sshKeys = obj.optInt("sshKeys"),
                    bytes = dataBytes + externalBytes,
                ),
                dataBytes = dataBytes,
                externalBytes = externalBytes,
                suRoots = suRoots,
                hasSecrets = obj.optBoolean("hasSecrets"),
            )
        }
    }
}

/** Where things sit inside the archive. */
internal object FullBackupLayout {
    const val MANIFEST = ".zt/manifest.json"
    const val SECRETS = ".zt/secrets.json"

    /** The app's data directory, one level per top-level child (`data/files`, `data/shared_prefs`). */
    const val DATA = "data/"

    /** `Android/data/<package>` on shared storage. */
    const val EXTERNAL = "external/"
}
