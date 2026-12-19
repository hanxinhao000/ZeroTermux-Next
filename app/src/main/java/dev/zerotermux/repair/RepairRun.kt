package dev.zerotermux.repair

import dev.zerotermux.plugins.LocalizedText
import dev.zerotermux.plugins.runs.PluginRunRecord

/** One recorded plugin script call, with the plugin's name for the repair page's list. */
internal data class RepairRun(val plugin: LocalizedText, val record: PluginRunRecord)
