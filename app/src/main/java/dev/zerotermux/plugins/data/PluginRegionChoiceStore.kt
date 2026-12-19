package dev.zerotermux.plugins.data

import android.util.Log
import dev.zerotermux.plugins.region.RegionChoices
import dev.zerotermux.plugins.region.RegionId
import dev.zerotermux.plugins.region.RegionPreference
import java.io.File
import java.io.IOException
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * Where the person's region choices (plugin order, decisions between replacers) are kept
 * for [PluginRegionRegistry]. The registry reads them once when it is built and saves the
 * whole value after every change, so an implementation that writes to disk only has to
 * encode [RegionChoices]. Implementations must not call back into the registry.
 */
internal interface PluginRegionChoiceStore {
    fun load(): RegionChoices

    fun save(choices: RegionChoices)
}

/** Keeps choices for the life of the process only; for tests and previews. */
internal class MemoryRegionChoiceStore(initial: RegionChoices = RegionChoices()) : PluginRegionChoiceStore {
    @Volatile
    private var choices: RegionChoices = initial

    override fun load(): RegionChoices = choices

    override fun save(choices: RegionChoices) {
        this.choices = choices
    }
}

/**
 * Keeps the person's choices in one app-private JSON file, so the order they set and the
 * replacer they picked survive restarts. Writes go to a temporary file renamed over the old
 * one, so a crash mid-write leaves the previous choices rather than half a file.
 *
 * A file that cannot be read or decoded loads as no choices, with a warning in the log:
 * competing replacers then stay undecided until the person chooses again, which is the safe
 * direction, as no replacer takes effect without a choice. Regions this version does not
 * know are dropped on load.
 */
internal class FileRegionChoiceStore(
    private val file: File,
    private val log: (message: String, error: Throwable) -> Unit = { message, error -> Log.w(TAG, message, error) },
) : PluginRegionChoiceStore {

    override fun load(): RegionChoices {
        if (!file.exists()) return RegionChoices()
        return try {
            decode(JSONObject(file.readText()))
        } catch (e: IOException) {
            log("region choices unreadable", e)
            RegionChoices()
        } catch (e: JSONException) {
            log("region choices undecodable", e)
            RegionChoices()
        }
    }

    override fun save(choices: RegionChoices) {
        val temporary = File(file.parentFile, "${file.name}.tmp")
        try {
            file.parentFile?.mkdirs()
            temporary.writeText(encode(choices).toString())
            if (!temporary.renameTo(file)) throw IOException("cannot replace ${file.name}")
        } catch (e: IOException) {
            log("region choices not saved", e)
        }
    }

    companion object {
        private const val TAG = "RegionChoices"

        /** The file's name under the app's files directory. */
        const val FILE_NAME = "plugin-region-choices.json"

        fun encode(choices: RegionChoices): JSONObject {
            val order = JSONObject()
            choices.order.forEach { (region, ids) -> order.put(region.toString(), JSONArray(ids)) }
            val preferences = JSONObject()
            choices.preferences.forEach { (region, pairs) ->
                preferences.put(
                    region.toString(),
                    JSONArray(pairs.map { JSONObject().put("preferred", it.preferred).put("over", it.over) }),
                )
            }
            return JSONObject().put("version", 1).put("order", order).put("preferences", preferences)
        }

        fun decode(json: JSONObject): RegionChoices {
            val order = json.optJSONObject("order")?.let { obj ->
                obj.keys().asSequence().mapNotNull { key ->
                    val region = RegionId.parse(key) ?: return@mapNotNull null
                    val ids = obj.getJSONArray(key)
                    region to (0 until ids.length()).map { ids.getString(it) }
                }.toMap()
            }.orEmpty()
            val preferences = json.optJSONObject("preferences")?.let { obj ->
                obj.keys().asSequence().mapNotNull { key ->
                    val region = RegionId.parse(key) ?: return@mapNotNull null
                    val pairs = obj.getJSONArray(key)
                    region to (0 until pairs.length()).map {
                        val pair = pairs.getJSONObject(it)
                        RegionPreference(pair.getString("preferred"), pair.getString("over"))
                    }.toSet()
                }.toMap()
            }.orEmpty()
            return RegionChoices(order, preferences)
        }
    }
}
