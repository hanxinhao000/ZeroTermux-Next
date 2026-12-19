package dev.zerotermux.plugins.host.data

import dev.zerotermux.common.writeFileAtomic
import dev.zerotermux.plugins.isPluginId
import java.io.File
import java.io.IOException
import org.json.JSONArray
import org.json.JSONObject

/** A write would exceed the per-value or per-plugin size limit. */
internal class PluginStateTooLarge(message: String) : Exception(message)

/**
 * The storage methods backend: small JSON values per plugin, kept in the app's own files (not
 * in any environment). Layout: `<root>/<pluginId>/plugin.json` for the plugin scope and
 * `env-<id>.json` per environment, each one JSON object of key to value. A write replaces
 * the whole file atomically, so a set either lands fully or not at all. All calls are
 * serialised so writes take effect in the order received. Updates and rollbacks never
 * touch this directory; uninstall calls [deletePlugin] and environment removal
 * [deleteEnvironment].
 */
internal class PluginStateStore(private val root: File) {
    private val lock = Any()

    /** The stored value, or null when [key] is absent; [exists] tells absent from stored null. */
    data class Entry(val exists: Boolean, val value: Any?)

    fun get(pluginId: String, environmentId: Long?, key: String): Entry = synchronized(lock) {
        val obj = read(file(pluginId, environmentId))
        if (!obj.has(key)) Entry(false, null) else Entry(true, toKotlin(obj.get(key)))
    }

    /** @throws PluginStateTooLarge when the value or the plugin's total would be over the limit. */
    fun set(pluginId: String, environmentId: Long?, key: String, value: Any?) = synchronized(lock) {
        val encodedValue = encodeJson(value)
        if (encodedValue.toByteArray().size > MAX_VALUE_BYTES) {
            throw PluginStateTooLarge("value over $MAX_VALUE_BYTES bytes")
        }
        val target = file(pluginId, environmentId)
        val obj = read(target)
        obj.put(key, JSONObject.wrap(value) ?: JSONObject.NULL)
        val bytes = obj.toString().toByteArray()
        val others = pluginFiles(pluginId).filter { it != target }.sumOf { it.length() }
        if (others + bytes.size > MAX_PLUGIN_BYTES) {
            throw PluginStateTooLarge("plugin state over $MAX_PLUGIN_BYTES bytes")
        }
        writeFileAtomic(target, bytes)
    }

    fun delete(pluginId: String, environmentId: Long?, key: String): Boolean = synchronized(lock) {
        val target = file(pluginId, environmentId)
        val obj = read(target)
        if (!obj.has(key)) return false
        obj.remove(key)
        writeFileAtomic(target, obj.toString().toByteArray())
        true
    }

    /** Keys starting with [prefix], in lexicographic order. */
    fun list(pluginId: String, environmentId: Long?, prefix: String): List<String> = synchronized(lock) {
        val obj = read(file(pluginId, environmentId))
        obj.keys().asSequence().filter { it.startsWith(prefix) }.sorted().toList()
    }

    /** Removes everything [pluginId] stored; the uninstall flow calls it. */
    fun deletePlugin(pluginId: String) = synchronized(lock) {
        File(root, requireId(pluginId)).deleteRecursively()
        Unit
    }

    /** Removes the environment-scoped state of every plugin; the environment removal calls it. */
    fun deleteEnvironment(environmentId: Long) = synchronized(lock) {
        root.listFiles()?.forEach { File(it, "env-$environmentId.json").delete() }
        Unit
    }

    private fun file(pluginId: String, environmentId: Long?): File =
        File(File(root, requireId(pluginId)), if (environmentId == null) "plugin.json" else "env-$environmentId.json")

    private fun pluginFiles(pluginId: String): List<File> =
        File(root, requireId(pluginId)).listFiles { f -> f.name.endsWith(".json") }?.toList().orEmpty()

    private fun requireId(pluginId: String): String {
        require(isPluginId(pluginId)) { "bad plugin id" }
        return pluginId
    }

    private fun read(file: File): JSONObject {
        if (!file.isFile) return JSONObject()
        try {
            return JSONObject(file.readText())
        } catch (e: org.json.JSONException) {
            throw IOException("plugin state file is damaged", e)
        }
    }

    private fun toKotlin(value: Any?): Any? = when (value) {
        null, JSONObject.NULL -> null
        is JSONObject -> value.keys().asSequence().associateWith { toKotlin(value.get(it)) }
        is JSONArray -> (0 until value.length()).map { toKotlin(value.get(it)) }
        else -> value
    }

    companion object {
        const val MAX_VALUE_BYTES = 64 * 1024
        const val MAX_PLUGIN_BYTES = 1024 * 1024
    }
}

/** JSON text of any value a decoded request may carry. */
internal fun encodeJson(value: Any?): String = when (val wrapped = JSONObject.wrap(value)) {
    null, JSONObject.NULL -> "null"
    is String -> JSONObject.quote(wrapped)
    else -> wrapped.toString()
}
