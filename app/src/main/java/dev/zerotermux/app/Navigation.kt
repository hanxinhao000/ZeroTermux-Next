package dev.zerotermux.app

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import dev.zerotermux.environment.Distribution
import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.settings.Destination

/** Every screen above the three top-level destinations. */
internal enum class Page {
    Settings, Debug, HomeDisplay, StartPage, Language, Permissions, Repair, Sync, SshKeys, SshKeyDetail,
    About, Licenses, LicenseDetail, Ai, Details, Terminal, SshTerminal, Creation, PluginHome, PluginDetail, PluginImport,
    RuntimeProfiles, RuntimeProfileDetail, TerminalSettings, ProblemReport, Community, Appearance, TerminalColors,
    AccessTemplates, AccessTemplateDetail, Mcp, McpService, McpServicePermission, RemoteAccess, RemoteAccessPermission,
    Files, SendTo, RepairRuns, PluginOrder, PluginBehaviors,
}

/** Identifies one screen; a change of key is a page transition, anything else updates in place. */
internal data class ScreenKey(
    val page: Page?,
    val environmentId: Long?,
    val itemId: String?,
    val sshHostId: String?,
    val depth: Int,
)

/**
 * Where the app is: the top-level destination, the page above it and what that page shows. Saved
 * with the activity, so returning from the background restores the exact page. Back goes to the
 * page's parent, and the parent chain also gives the depth that decides the slide direction.
 */
@Stable
internal class AppNavigation(startPage: Destination) {
    var destination by mutableStateOf(startPage)
    var page by mutableStateOf<Page?>(null)
    var environmentId by mutableStateOf<Long?>(null)
    var terminalSessionId by mutableStateOf<Long?>(null)
    var sshSessionId by mutableStateOf<String?>(null)
    var pluginId by mutableStateOf<String?>(null)
    var sshKeyId by mutableStateOf<String?>(null)
    var accessTemplateId by mutableStateOf<String?>(null)
    var runtimeProfileId by mutableStateOf<String?>(null)
    var runtimeProfileRuntime by mutableStateOf<RuntimeKind?>(null)
    var mcpServiceId by mutableStateOf<String?>(null)
    var licenseId by mutableStateOf<String?>(null)
    var createFor by mutableStateOf<Distribution?>(null)
    /** Permissions opened from settings go back to settings; opened from the home reminder, back to home. */
    var permissionsFromSettings by mutableStateOf(false)
    /** A terminal opened from environment details goes back to the details. */
    var terminalFromDetails by mutableStateOf(false)
    /** The terminal opens with its AI conversation showing; set by an AI session row, cleared on arrival. */
    var terminalOpenAi by mutableStateOf(false)
    /** A plugin opened from environment details goes back to the details. */
    var pluginFromDetails by mutableStateOf(false)
    /** The plugin details were opened from the plugin's own page, which back returns to. */
    var pluginDetailFromHome by mutableStateOf(false)
    /** The page a problem report was opened from; back returns there. */
    var reportOrigin by mutableStateOf<Page?>(null)
    /** Community groups opened from a problem report go back to the report; from About, back to About. */
    var communityFromReport by mutableStateOf(false)
    /** A template opened from a service's permission page goes back there instead of to the template list. */
    var templateOrigin by mutableStateOf<Page?>(null)
    /** A runtime profile opened from creation or details goes back there instead of to Settings > Runtime configurations. */
    var runtimeProfileOrigin by mutableStateOf<Page?>(null)
    /** The SSH host the Files page shows; null when it shows the environment in [environmentId]. */
    var filesHostId by mutableStateOf<String?>(null)
    /** Files opened from environment details goes back to the details. */
    var filesFromDetails by mutableStateOf(false)

    private fun Page.parent(): Page? = when (this) {
        Page.SshKeyDetail -> Page.SshKeys
        Page.RuntimeProfileDetail -> runtimeProfileOrigin ?: Page.RuntimeProfiles
        Page.AccessTemplateDetail -> templateOrigin ?: Page.AccessTemplates
        Page.McpServicePermission -> Page.McpService
        Page.McpService -> Page.Mcp
        Page.RemoteAccessPermission -> Page.RemoteAccess
        Page.LicenseDetail -> Page.Licenses
        Page.Licenses -> Page.About
        Page.Community -> if (communityFromReport) Page.ProblemReport else Page.About
        Page.Debug, Page.Language, Page.Sync, Page.SshKeys, Page.About, Page.Ai,
        Page.RuntimeProfiles, Page.TerminalSettings, Page.Appearance, Page.AccessTemplates, Page.Mcp, Page.RemoteAccess -> Page.Settings
        Page.TerminalColors, Page.StartPage, Page.HomeDisplay -> Page.Appearance
        Page.Permissions -> Page.Settings.takeIf { permissionsFromSettings }
        Page.Terminal -> Page.Details.takeIf { terminalFromDetails }
        Page.PluginDetail -> if (pluginDetailFromHome) Page.PluginHome else Page.Details.takeIf { pluginFromDetails }
        Page.PluginHome -> Page.Details.takeIf { pluginFromDetails }
        Page.ProblemReport -> reportOrigin?.takeIf { it != Page.ProblemReport }
        Page.Files -> Page.Details.takeIf { filesFromDetails }
        Page.RepairRuns -> Page.Repair
        else -> null
    }

    private fun Page?.depth(): Int = if (this == null) 0 else 1 + parent().depth()

    val depth: Int get() = page.depth()

    fun open(target: Page) {
        page = target
    }

    /** The page [back] would land on, without going there. Null is the top level. */
    fun backPage(environmentExists: Boolean): Page? {
        val current = page ?: return null
        val parent = current.parent()
        return parent?.takeIf { current != Page.Terminal || environmentExists }
    }

    fun depthOf(target: Page?): Int = target.depth()

    /** Back: to the parent page if there is one, otherwise to the top level with the page's state cleared. */
    fun back(environmentExists: Boolean) {
        val current = page ?: return
        val parent = backPage(environmentExists)
        if (parent != null) {
            if (current == Page.Terminal) terminalFromDetails = false
            if (current == Page.PluginDetail) {
                if (pluginDetailFromHome) pluginDetailFromHome = false else pluginFromDetails = false
            }
            if (current == Page.PluginHome) pluginFromDetails = false
            if (current == Page.ProblemReport) reportOrigin = null
            if (current == Page.Community) communityFromReport = false
            if (current == Page.AccessTemplateDetail) templateOrigin = null
            if (current == Page.RuntimeProfileDetail) runtimeProfileOrigin = null
            if (current == Page.Files) filesFromDetails = false
            page = parent
            return
        }
        page = null
        when (current) {
            Page.PluginDetail, Page.PluginHome -> {
                pluginId = null
                pluginFromDetails = false
                pluginDetailFromHome = false
            }
            else -> {
                environmentId = null
                terminalSessionId = null
                sshSessionId = null
                licenseId = null
                createFor = null
                reportOrigin = null
                filesHostId = null
                filesFromDetails = false
            }
        }
    }

    fun showTerminal(environment: Long, session: Long) {
        terminalFromDetails = page == Page.Details
        environmentId = environment
        terminalSessionId = session
        page = Page.Terminal
    }

    fun openSshSession(id: String) {
        sshSessionId = id
        page = Page.SshTerminal
    }

    /** What a launcher shortcut starts from: the top level, nothing open, no dialogs. */
    fun resetToTop() {
        page = null
        environmentId = null
        terminalSessionId = null
        sshSessionId = null
        pluginId = null
        sshKeyId = null
        accessTemplateId = null
        runtimeProfileId = null
        runtimeProfileRuntime = null
        mcpServiceId = null
        licenseId = null
        createFor = null
        permissionsFromSettings = false
        terminalFromDetails = false
        pluginFromDetails = false
        pluginDetailFromHome = false
        reportOrigin = null
        communityFromReport = false
        templateOrigin = null
        runtimeProfileOrigin = null
        filesHostId = null
        filesFromDetails = false
    }

    companion object {
        val Saver: Saver<AppNavigation, Any> = listSaver(
            save = {
                listOf(
                    it.destination.name, it.page?.name, it.environmentId, it.terminalSessionId, it.sshSessionId,
                    it.pluginId, it.sshKeyId, it.licenseId, it.createFor?.name, it.permissionsFromSettings, it.terminalFromDetails,
                    it.pluginFromDetails, it.reportOrigin?.name, it.communityFromReport, it.accessTemplateId,
                    it.mcpServiceId, it.pluginDetailFromHome, it.templateOrigin?.name,
                    it.runtimeProfileId, it.runtimeProfileRuntime?.name, it.runtimeProfileOrigin?.name,
                    it.filesHostId, it.filesFromDetails,
                )
            },
            restore = { saved ->
                AppNavigation(Destination.valueOf(saved[0] as String)).apply {
                    page = (saved[1] as String?)?.let(Page::valueOf)
                    environmentId = saved[2] as Long?
                    terminalSessionId = saved[3] as Long?
                    sshSessionId = saved[4] as String?
                    pluginId = saved[5] as String?
                    sshKeyId = saved[6] as String?
                    licenseId = saved[7] as String?
                    createFor = (saved[8] as String?)?.let(Distribution::valueOf)
                    permissionsFromSettings = saved[9] as Boolean
                    terminalFromDetails = saved[10] as Boolean
                    pluginFromDetails = saved[11] as Boolean
                    reportOrigin = (saved[12] as String?)?.let(Page::valueOf)
                    communityFromReport = saved[13] as Boolean
                    accessTemplateId = saved[14] as String?
                    mcpServiceId = saved[15] as String?
                    pluginDetailFromHome = saved[16] as Boolean
                    templateOrigin = (saved[17] as String?)?.let(Page::valueOf)
                    runtimeProfileId = saved[18] as String?
                    runtimeProfileRuntime = (saved[19] as String?)?.let(RuntimeKind::valueOf)
                    runtimeProfileOrigin = (saved[20] as String?)?.let(Page::valueOf)
                    filesHostId = saved[21] as String?
                    filesFromDetails = saved[22] as Boolean
                }
            },
        )
    }
}

@Composable
internal fun rememberAppNavigation(startPage: Destination): AppNavigation =
    rememberSaveable(saver = AppNavigation.Saver) { AppNavigation(startPage) }


/** The leaving page keeps drawing what it showed, even after its state was cleared. */
@Composable
internal fun <T : Any> latestNonNull(value: T?): T? {
    val held = remember { arrayOfNulls<Any>(1) }
    if (value != null) held[0] = value
    @Suppress("UNCHECKED_CAST")
    return held[0] as T?
}
