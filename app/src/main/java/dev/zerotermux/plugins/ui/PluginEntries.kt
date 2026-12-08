package dev.zerotermux.plugins.ui

import androidx.compose.runtime.Composable
import dev.zerotermux.common.stringResource
import dev.zerotermux.plugins.InstalledPlugin
import dev.zerotermux.plugins.LocalizedText
import dev.zerotermux.plugins.Plugin
import dev.zerotermux.plugins.PluginEntry
import dev.zerotermux.plugins.dataOnly
import dev.zerotermux.plugins.declaredChanges
import dev.zerotermux.plugins.distribution
import dev.zerotermux.plugins.labelRes

/**
 * The catalog example as a [PluginEntry]; strings resolve to the current locale here so the
 * entry itself stays plain data.
 */
@Composable
internal fun Plugin.toEntry(): PluginEntry = PluginEntry(
    id = id,
    name = LocalizedText(stringResource(name), null),
    summary = LocalizedText(stringResource(summary), null),
    about = LocalizedText(stringResource(about), null),
    developer = developer ?: stringResource(developerRes!!),
    verified = verified,
    version = version,
    installs = installs,
    license = license,
    sourceUrl = sourceUrl,
    feedbackUrl = feedbackUrl,
    icon = icon,
    worksIn = worksIn,
    runtimes = runtimes,
    uiChanges = uiChanges,
    execChanges = execChanges,
    whatsNew = LocalizedText(stringResource(whatsNew), null),
    installed = null,
    origin = null,
    sharedBy = null,
    dataOnly = execChanges.isEmpty(),
)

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
        worksIn = manifest.environments?.map { it.distribution }?.toList(),
        runtimes = null,
        uiChanges = changes.ui.map { it.labelRes },
        execChanges = changes.exec.map { it.labelRes },
        whatsNew = null,
        installed = this,
        origin = null,
        sharedBy = null,
        dataOnly = manifest.dataOnly,
    )
}
