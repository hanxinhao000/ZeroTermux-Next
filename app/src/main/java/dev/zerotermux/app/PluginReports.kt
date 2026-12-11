package dev.zerotermux.app

import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.plugins.InstalledPlugin
import dev.zerotermux.report.ProblemReportDraft
import dev.zerotermux.report.ReportPlugin
import dev.zerotermux.report.pluginReportDraft

/**
 * The problem report for a plugin script that timed out, crashed or answered nothing readable:
 * the plugin's published id and version and the action that ran, never what the script printed.
 */
internal fun pluginFailureReport(
    failure: String,
    plugin: InstalledPlugin,
    actionId: String?,
    environment: LinuxEnvironment?,
): ProblemReportDraft = pluginReportDraft(
    failure,
    ReportPlugin(plugin.manifest.id, plugin.manifest.version, actionId),
    environment,
)
