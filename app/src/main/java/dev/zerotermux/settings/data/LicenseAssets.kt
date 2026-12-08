package dev.zerotermux.settings.data

import android.content.res.AssetManager
import dev.zerotermux.settings.LicenseCatalog
import dev.zerotermux.settings.LicenseComponent
import dev.zerotermux.settings.LicenseText
import java.io.IOException
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** Reads the bundled open-source manifest (assets/licenses.json) and license texts (assets/licenses/). */
object LicenseAssets {
    private const val MANIFEST = "licenses.json"
    private const val TEXT_DIR = "licenses/"

    fun load(assets: AssetManager): LicenseCatalog? = try {
        assets.open(MANIFEST).bufferedReader(Charsets.UTF_8).use { parse(it.readText()) }
    } catch (e: IOException) {
        null
    }

    /** Full license text for [component]; null when the file is missing or unreadable. */
    fun text(assets: AssetManager, component: LicenseComponent): String? = try {
        assets.open(TEXT_DIR + component.licenseText).bufferedReader(Charsets.UTF_8).use { it.readText() }
    } catch (e: IOException) {
        null
    }

    /** Parses the manifest text; null when a required field is missing or the shape is wrong. */
    fun parse(text: String): LicenseCatalog? = try {
        val root = JSONObject(text)
        val array = root.getJSONArray("components")
        LicenseCatalog(
            releasePage = root.optString("releasePage"),
            components = (0 until array.length()).map { parseComponent(array.getJSONObject(it)) },
        )
    } catch (e: JSONException) {
        null
    } catch (e: IllegalArgumentException) {
        null
    }

    private fun parseComponent(json: JSONObject): LicenseComponent {
        val license = localized(json.get("license"))
            ?: throw JSONException("component license must be a string or {en, zh}")
        return LicenseComponent(
            id = json.getString("id"),
            name = json.getString("name"),
            purpose = json.opt("purpose")?.let(::localized),
            license = license,
            licenseText = json.optString("licenseText").ifEmpty { license.en + ".txt" },
            source = json.optString("source").ifEmpty { null },
            version = json.optString("version").ifEmpty { null },
            upstream = json.optString("upstream").ifEmpty { null },
            maven = json.optJSONArray("maven")?.let { array ->
                (0 until array.length()).map { array.getString(it) }
            }.orEmpty(),
            modified = json.optBoolean("modified", false),
            modifications = json.opt("modifications")?.let(::localized),
        )
    }

    /** Accepts either a plain string or an {"en": ..., "zh": ...} object. */
    private fun localized(value: Any?): LicenseText? = when (value) {
        is String -> LicenseText(value)
        is JSONObject -> {
            val en = value.optString("en")
            if (en.isEmpty()) {
                null
            } else {
                LicenseText(en, value.optString("zh").ifEmpty { null })
            }
        }
        else -> null
    }
}
