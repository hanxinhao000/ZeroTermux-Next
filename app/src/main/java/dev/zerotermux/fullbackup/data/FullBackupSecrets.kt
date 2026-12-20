package dev.zerotermux.fullbackup.data

import java.io.IOException
import java.security.MessageDigest
import java.util.Base64
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener

/**
 * Secrets the app seals with a device-bound Keystore key cannot be opened on another device,
 * so a full data package carries them as plaintext inside the (passphrase-encrypted) package
 * and the importing device seals them again with its own key. This file is the platform-free
 * half: it finds sealed values through [SecretLocation]s, opens them through a [SecretSealer]
 * and writes them back through a [SecretStore]; the Android side only supplies those three.
 */
internal interface SecretSealer {
    fun seal(plain: ByteArray): ByteArray

    /** Throws when the blob cannot be opened: the key is lost or the stored copy is damaged. */
    fun open(sealed: ByteArray): ByteArray
}

/** The string entries of one preferences file. */
internal interface SecretStore {
    /** Keys whose value is a string. */
    fun keys(): Set<String>
    fun get(key: String): String?

    /** Writes synchronously; false when the value did not reach storage. */
    fun commit(key: String, value: String): Boolean
}

/** Which keys of a preferences file hold sealed data. */
internal sealed interface KeyMatch {
    fun matches(key: String): Boolean

    class Exact(val key: String) : KeyMatch {
        override fun matches(key: String) = key == this.key
    }

    class Prefix(val prefix: String) : KeyMatch {
        override fun matches(key: String) = key.startsWith(prefix)
    }

    /** Every string value of the file is sealed. */
    object Every : KeyMatch {
        override fun matches(key: String) = true
    }
}

/** One step from the JSON document in a value to a sealed field. */
internal sealed interface PathStep {
    class Field(val name: String) : PathStep

    /** Every element of a JSON array. */
    object Each : PathStep
}

/**
 * Where one kind of sealed data lives. An empty [path] means the whole value is the base64
 * blob; otherwise the value is a JSON document and [path] leads to string fields holding it.
 */
internal class SecretLocation(
    val prefs: String,
    val alias: String,
    val keys: KeyMatch,
    val path: List<PathStep> = emptyList(),
) {
    /** Whether [pointer] could have been produced by this location for a key it matches. */
    fun accepts(pointer: String): Boolean {
        val tokens = SecretPointer.tokens(pointer) ?: return false
        if (tokens.size != path.size) return false
        return path.indices.all { index ->
            when (val step = path[index]) {
                is PathStep.Field -> tokens[index] == step.name
                PathStep.Each -> tokens[index].toIntOrNull()?.let { it >= 0 } == true
            }
        }
    }
}

internal class ExportedSecrets(
    /** The document to put in the package; holds plaintext, so callers zero it after use. */
    val json: ByteArray,
    /** Secrets written to [json]. */
    val count: Int,
    /** Sealed values that could not be opened; left out and untouched on import. */
    val unreadable: Int,
)

internal class RebindResult(
    /** Secrets sealed again with this device's keys. */
    val rebound: Int,
    /** Entries whose place is gone from the restored data. */
    val missing: Int,
    /** Entries whose place now holds a different sealed value than the one exported. */
    val changed: Int,
    /** Entries no known location accepts; they are never written. */
    val unknown: Int,
)

/** The secrets document is not one this app can apply. */
internal class SecretsDocumentException(message: String, cause: Throwable? = null) :
    Exception(message, cause)

internal object SecretPointer {
    fun of(vararg tokens: String): String = tokens.joinToString("") { "/" + escape(it) }

    /** Null when [pointer] is not a pointer; the empty pointer is the whole value. */
    fun tokens(pointer: String): List<String>? {
        if (pointer.isEmpty()) return emptyList()
        if (pointer[0] != '/') return null
        return pointer.substring(1).split('/').map { it.replace("~1", "/").replace("~0", "~") }
    }

    private fun escape(token: String) = token.replace("~", "~0").replace("/", "~1")
}

internal class FullBackupSecretsCodec(
    private val locations: List<SecretLocation>,
    private val stores: (prefs: String) -> SecretStore,
    private val sealers: (alias: String) -> SecretSealer,
) {
    /** Opens every sealed value of the live data and writes the plaintexts into one document. */
    fun export(): ExportedSecrets {
        val entries = JSONArray()
        val seen = HashSet<String>()
        var unreadable = 0
        for (location in locations) {
            val store = stores(location.prefs)
            val sealer = sealers(location.alias)
            for (key in store.keys().filter(location.keys::matches).sorted()) {
                val raw = store.get(key)?.takeIf { it.isNotEmpty() } ?: continue
                val leaves = try {
                    leavesOf(raw, location.path)
                } catch (e: JSONException) {
                    unreadable++
                    continue
                }
                for ((pointer, encoded) in leaves) {
                    // Two locations can cover one value; it must be written once.
                    if (!seen.add("${location.prefs}\u0000$key\u0000$pointer")) continue
                    val sealed = decode(encoded)
                    val plain = sealed?.let { open(sealer, it) }
                    if (sealed == null || plain == null) {
                        unreadable++
                        continue
                    }
                    try {
                        entries.put(
                            JSONObject()
                                .put("prefs", location.prefs)
                                .put("key", key)
                                .put("path", pointer)
                                .put("alias", location.alias)
                                .put("sealedSha256", sha256(sealed))
                                .put("plain", Base64.getEncoder().encodeToString(plain)),
                        )
                    } finally {
                        plain.fill(0)
                    }
                }
            }
        }
        val document = JSONObject()
            .put("format", FORMAT)
            .put("schema", SCHEMA)
            .put("entries", entries)
        return ExportedSecrets(document.toString().toByteArray(Charsets.UTF_8), entries.length(), unreadable)
    }

    /**
     * Seals the document's plaintexts with this device's keys and writes them back where they
     * were found. A value is only replaced when it still is the sealed value the plaintext was
     * opened from. A sealer or write failure is thrown; entries done before it stay done, and
     * a retry then reports them as changed.
     */
    fun rebind(json: ByteArray): RebindResult {
        val entries = parse(json)
        var rebound = 0
        var missing = 0
        var changed = 0
        var unknown = 0
        val groups = LinkedHashMap<Pair<String, String>, MutableList<Pair<Entry, SecretLocation>>>()
        val done = HashSet<String>()
        for (entry in entries) {
            val location = locations.firstOrNull {
                it.prefs == entry.prefs && it.alias == entry.alias && it.keys.matches(entry.key) &&
                    it.accepts(entry.pointer)
            }
            if (location == null) {
                unknown++
                continue
            }
            if (!done.add("${entry.prefs}\u0000${entry.key}\u0000${entry.pointer}")) continue
            groups.getOrPut(entry.prefs to entry.key) { mutableListOf() }.add(entry to location)
        }
        for ((target, group) in groups) {
            val store = stores(target.first)
            val raw = store.get(target.second)?.takeIf { it.isNotEmpty() }
            if (raw == null) {
                missing += group.size
                continue
            }
            val result = rebindValue(store, target.second, raw, group)
            rebound += result.rebound
            missing += result.missing
            changed += result.changed
        }
        return RebindResult(rebound, missing, changed, unknown)
    }

    private class Counts(var rebound: Int = 0, var missing: Int = 0, var changed: Int = 0)

    private fun rebindValue(
        store: SecretStore,
        key: String,
        raw: String,
        group: List<Pair<Entry, SecretLocation>>,
    ): Counts {
        val counts = Counts()
        val whole = group.firstOrNull { it.first.pointer.isEmpty() }
        if (whole != null) {
            if (!stillSealed(raw, whole.first)) {
                counts.changed++
            } else {
                write(store, key, reseal(whole.first, whole.second))
                counts.rebound++
            }
            return counts
        }
        val root = try {
            JSONTokener(raw).nextValue()
        } catch (e: JSONException) {
            counts.changed += group.size
            return counts
        }
        for ((entry, location) in group) {
            val slot = locate(root, SecretPointer.tokens(entry.pointer).orEmpty())
            val current = slot?.get()
            when {
                slot == null || current == null -> counts.missing++
                !stillSealed(current, entry) -> counts.changed++
                else -> {
                    slot.set(reseal(entry, location))
                    counts.rebound++
                }
            }
        }
        if (counts.rebound > 0) write(store, key, root.toString())
        return counts
    }

    private fun write(store: SecretStore, key: String, value: String) {
        if (!store.commit(key, value)) throw IOException("a sealed secret could not be written back")
    }

    private fun reseal(entry: Entry, location: SecretLocation): String {
        val plain = Base64.getDecoder().decode(entry.plain)
        try {
            return Base64.getEncoder().encodeToString(sealers(location.alias).seal(plain))
        } finally {
            plain.fill(0)
        }
    }

    private fun stillSealed(current: String, entry: Entry): Boolean =
        decode(current)?.let { sha256(it) == entry.sealedSha256 } == true

    /** A string slot inside a parsed value, reachable for reading and replacing. */
    private class Slot(val get: () -> String?, val set: (String) -> Unit)

    private fun locate(root: Any?, tokens: List<String>): Slot? {
        var node = root
        for (token in tokens.dropLast(1)) {
            val parent = node
            node = when (parent) {
                is JSONObject -> parent.opt(token)
                is JSONArray -> token.toIntOrNull()?.takeIf { it in 0 until parent.length() }?.let { parent.opt(it) }
                else -> null
            } ?: return null
        }
        val last = tokens.lastOrNull() ?: return null
        val holder = node
        return when (holder) {
            is JSONObject -> Slot({ holder.opt(last) as? String }, { holder.put(last, it) })
            is JSONArray -> {
                val index = last.toIntOrNull()?.takeIf { it in 0 until holder.length() } ?: return null
                Slot({ holder.opt(index) as? String }, { holder.put(index, it) })
            }
            else -> null
        }
    }

    private class Entry(
        val prefs: String,
        val key: String,
        val pointer: String,
        val alias: String,
        val sealedSha256: String,
        val plain: String,
    )

    private fun parse(json: ByteArray): List<Entry> {
        val document = try {
            JSONObject(String(json, Charsets.UTF_8))
        } catch (e: JSONException) {
            throw SecretsDocumentException("the secrets document is not readable", e)
        }
        if (document.optString("format") != FORMAT) {
            throw SecretsDocumentException("not a secrets document")
        }
        val schema = document.optInt("schema", -1)
        if (schema != SCHEMA) throw SecretsDocumentException("unsupported secrets schema $schema")
        val array = document.optJSONArray("entries")
            ?: throw SecretsDocumentException("the secrets document has no entries")
        val entries = (0 until array.length()).map { index ->
            val item = array.optJSONObject(index)
                ?: throw SecretsDocumentException("entry $index is not an object")
            fun text(name: String) = (item.opt(name) as? String)
                ?: throw SecretsDocumentException("entry $index has no $name")
            val entry = Entry(
                prefs = text("prefs").also { if (it.isEmpty()) throw SecretsDocumentException("entry $index has no prefs") },
                key = text("key").also { if (it.isEmpty()) throw SecretsDocumentException("entry $index has no key") },
                pointer = text("path"),
                alias = text("alias"),
                sealedSha256 = text("sealedSha256"),
                plain = text("plain"),
            )
            if (SecretPointer.tokens(entry.pointer) == null) {
                throw SecretsDocumentException("entry $index has a bad path")
            }
            try {
                Base64.getDecoder().decode(entry.plain).fill(0)
            } catch (e: IllegalArgumentException) {
                throw SecretsDocumentException("entry $index is not base64", e)
            }
            entry
        }
        // One value is either a whole blob or a JSON document, never both.
        entries.groupBy { it.prefs to it.key }.forEach { (target, group) ->
            if (group.any { it.pointer.isEmpty() } && group.any { it.pointer.isNotEmpty() }) {
                throw SecretsDocumentException("${target.first}/${target.second} mixes whole and field entries")
            }
        }
        return entries
    }

    private fun leavesOf(raw: String, path: List<PathStep>): List<Pair<String, String>> {
        if (path.isEmpty()) return listOf("" to raw)
        val leaves = mutableListOf<Pair<String, String>>()
        collect(JSONTokener(raw).nextValue(), path, 0, emptyList(), leaves)
        return leaves
    }

    private fun collect(
        node: Any?,
        path: List<PathStep>,
        depth: Int,
        trail: List<String>,
        into: MutableList<Pair<String, String>>,
    ) {
        if (depth == path.size) {
            (node as? String)?.takeIf { it.isNotEmpty() }?.let { into += SecretPointer.of(*trail.toTypedArray()) to it }
            return
        }
        when (val step = path[depth]) {
            is PathStep.Field -> (node as? JSONObject)?.opt(step.name)
                ?.let { collect(it, path, depth + 1, trail + step.name, into) }
            PathStep.Each -> (node as? JSONArray)?.let { array ->
                for (index in 0 until array.length()) {
                    collect(array.opt(index), path, depth + 1, trail + index.toString(), into)
                }
            }
        }
    }

    private fun decode(encoded: String): ByteArray? = try {
        // The MIME decoder tolerates the line breaks older writers may have left in.
        Base64.getMimeDecoder().decode(encoded)
    } catch (e: IllegalArgumentException) {
        null
    }

    private fun open(sealer: SecretSealer, sealed: ByteArray): ByteArray? = try {
        sealer.open(sealed)
    } catch (e: Exception) {
        // Keystore failures surface as many unchecked provider exceptions; any of them means
        // this copy is lost, which is counted rather than fatal for the other secrets.
        null
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    companion object {
        const val FORMAT = "zerotermux-full-backup-secrets"
        const val SCHEMA = 1
    }
}
