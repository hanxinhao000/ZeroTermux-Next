package dev.zerotermux.app

import dev.zerotermux.plugins.LocalizedText
import dev.zerotermux.plugins.runs.PluginRunRecord

/** One recorded plugin script call, with the plugin's name, before the app layer hands it to the repair page. */
internal data class RepairRunEntry(val plugin: LocalizedText, val record: PluginRunRecord)
