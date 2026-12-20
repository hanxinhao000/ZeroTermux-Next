package dev.zerotermux.plugins.ui

import dev.zerotermux.plugins.InstalledPlugin
import dev.zerotermux.plugins.PluginEntry
import dev.zerotermux.plugins.dataOnly
import dev.zerotermux.plugins.declaredChanges
import dev.zerotermux.plugins.execLabels
import dev.zerotermux.plugins.labelRes
import dev.zerotermux.plugins.runsEnvironmentCode
import dev.zerotermux.plugins.usesJsEngine

/** An installed plugin's manifest as a [PluginEntry]; what the manifest cannot say stays null. */
internal fun InstalledPlugin.toEntry(): PluginEntry {
    val changes = declaredChanges(manifest)
    return PluginEntry(
        id = manifest.id,
        name = manifest.name,
        summary = manifest.summary,
        about = manifest.description,
        developer = manifest.developer,
        verified = false,
        version = manifest.version,
        installs = null,
        license = manifest.license,
        sourceUrl = manifest.sourceUrl,
        feedbackUrl = manifest.feedbackUrl,
        icon = null,
        environments = manifest.environments,
        runtimes = null,
        uiChanges = changes.ui.map { it.labelRes },
        execChanges = changes.execLabels,
        whatsNew = null,
        installed = this,
        origin = null,
        sharedBy = null,
        dataOnly = manifest.dataOnly,
        requires = manifest.requires,
        vectorIcon = icon,
        behaviors = changes.behaviors,
        usesJsEngine = manifest.usesJsEngine,
        runsEnvironmentCode = manifest.runsEnvironmentCode,
    )
}
