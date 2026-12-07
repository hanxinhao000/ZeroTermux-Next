package io.zerotermux.next.plugins.data

import android.content.Context
import io.zerotermux.next.environment.LinuxEnvironment
import io.zerotermux.next.environment.RuntimeKind
import io.zerotermux.next.environment.RuntimeProfile
import io.zerotermux.next.environment.data.environmentFilesPresent
import io.zerotermux.next.environment.data.environmentLaunchSpec
import io.zerotermux.next.plugins.InstalledPlugin
import io.zerotermux.next.plugins.PanelContribution
import io.zerotermux.next.plugins.PanelSchema
import io.zerotermux.next.plugins.PluginCallResult
import io.zerotermux.next.plugins.PluginEnvironmentInfo
import io.zerotermux.next.plugins.PluginKind
import io.zerotermux.next.plugins.PluginPanelData
import io.zerotermux.next.plugins.PluginPanelResult
import io.zerotermux.next.plugins.panelItems
import io.zerotermux.next.plugins.PluginRequest
import io.zerotermux.next.plugins.PluginScriptResult
import io.zerotermux.next.plugins.SCRIPT_HOST_RUNTIMES
import io.zerotermux.next.plugins.pluginEnvironment
import io.zerotermux.next.runtime.LaunchSpec
import io.zerotermux.next.runtime.data.runtimePaths
import java.io.File
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Runs plugin scripts inside environments (doc/plugins.md, Script protocol). A call builds
 * the same launch a terminal session would get, swaps the program for `sh <script>` through
 * [PluginScriptLaunch], writes the protocol request to the script's standard input and reads
 * the answer through [PluginScriptRunner].
 */
internal class PluginRuntime(context: Context) {
    private val appContext = context.applicationContext
    private val paths = runtimePaths(appContext)
    private val pluginsRoot = File(appContext.filesDir, PluginDirs.ROOT)
    private val dataRoot = File(appContext.filesDir, PluginDirs.DATA)

    /** Whether [environment] can host plugin scripts: real files on a runtime with a script launch. */
    fun supportsScripts(environment: LinuxEnvironment): Boolean =
        environment.runtime in SCRIPT_HOST_RUNTIMES &&
            environmentFilesPresent(appContext.filesDir, environment)

    /**
     * One script call. [kind] picks the default timeout; [values] is the request payload
     * (form values, the selected panel item). The plugin must be enabled and apply to
     * [environment] — the callers filter contributions, this does not check again.
     */
    suspend fun call(
        plugin: InstalledPlugin,
        environment: LinuxEnvironment,
        profile: RuntimeProfile?,
        kind: PluginKind,
        script: String,
        values: Map<String, Any?> = emptyMap(),
    ): PluginCallResult {
        // Building the spec touches the filesystem (rootfs checks, resolv.conf, the data
        // directory), so it runs on the IO dispatcher like the process spawn itself.
        val spec = try {
            withContext(Dispatchers.IO) { scriptSpec(plugin, environment, profile, script) }
        } catch (e: IOException) {
            // Launch errors are internal; the interface words the failure itself.
            return PluginCallResult.Failed(kind = null, message = null)
        } catch (e: RuntimeException) {
            return PluginCallResult.Failed(kind = null, message = null)
        } ?: return PluginCallResult.Unsupported
        val request = PluginRequest(
            kind = kind,
            environment = PluginEnvironmentInfo(environment.id, environment.distribution.pluginEnvironment),
            values = values,
        )
        // Only the kinds with a protocol timeout reach this call; runtime and task scripts
        // set their own and are not wired yet.
        val timeout = checkNotNull(PluginScriptProtocol.defaultTimeoutMs(kind)) { "no timeout for $kind" }
        return try {
            when (val result = PluginScriptRunner.run(spec, request, timeout)) {
                is PluginScriptResult.Responded -> PluginCallResult.Responded(result.response)
                is PluginScriptResult.Failed -> PluginCallResult.Failed(
                    result.failure.kind,
                    PluginScriptProtocol.failureMessage(result.failure),
                )
            }
        } catch (e: IOException) {
            PluginCallResult.Failed(kind = null, message = null)
        }
    }

    /** Loads a panel: parses its schema file, then runs panel.load for the values and items. */
    suspend fun loadPanel(
        plugin: InstalledPlugin,
        panel: PanelContribution,
        environment: LinuxEnvironment,
        profile: RuntimeProfile?,
    ): PluginPanelResult {
        val schema = readSchema(plugin, panel) ?: return PluginPanelResult.Failed(null)
        return when (val result = call(plugin, environment, profile, PluginKind.PanelLoad, panel.script)) {
            PluginCallResult.Unsupported -> PluginPanelResult.Unsupported
            is PluginCallResult.Failed -> PluginPanelResult.Failed(result.message)
            is PluginCallResult.Responded -> {
                val response = result.response
                if (!response.ok) {
                    PluginPanelResult.Failed(response.error)
                } else {
                    PluginPanelResult.Ready(
                        PluginPanelData(
                            schema = schema,
                            values = response.values ?: emptyMap(),
                            items = panelItems(response.items),
                        ),
                    )
                }
            }
        }
    }

    /** Submits a panel's values (or the tapped list item's id under "item") to its script. */
    suspend fun submitPanel(
        plugin: InstalledPlugin,
        panel: PanelContribution,
        environment: LinuxEnvironment,
        profile: RuntimeProfile?,
        values: Map<String, Any?>,
    ): PluginCallResult = call(plugin, environment, profile, PluginKind.PanelSubmit, panel.script, values)

    private suspend fun readSchema(plugin: InstalledPlugin, panel: PanelContribution): PanelSchema? =
        withContext(Dispatchers.IO) {
            val versionDir = File(pluginsRoot, plugin.id).resolve(plugin.manifest.version)
            val file = File(versionDir, panel.schema)
            if (!file.toPath().normalize().startsWith(versionDir.toPath())) return@withContext null
            runCatching { file.takeIf { it.isFile }?.readText() }.getOrNull()
                ?.let(PluginDataFiles::parsePanelSchema)
        }

    /**
     * The session launch for [environment] with the plugin's files bound in and `sh <script>`
     * as the program. Null when the environment cannot host scripts.
     */
    private fun scriptSpec(
        plugin: InstalledPlugin,
        environment: LinuxEnvironment,
        profile: RuntimeProfile?,
        script: String,
    ): LaunchSpec? {
        if (!supportsScripts(environment)) return null
        val base = environmentLaunchSpec(appContext.filesDir, paths, environment, profile) ?: return null
        val files = PluginScriptLaunch.PluginFiles(
            id = plugin.id,
            dir = File(pluginsRoot, plugin.id).resolve(plugin.manifest.version).path,
            // The data directory is created on first use so the read-write bind always has a target.
            dataDir = File(dataRoot, plugin.id).apply { mkdirs() }.path,
        )
        if (!File(files.dir).isDirectory) return null
        return when (environment.runtime) {
            RuntimeKind.Termux -> PluginScriptLaunch.termuxProot(base, files, script)
            RuntimeKind.PRoot -> PluginScriptLaunch.rootfsProot(base, files, script)
            RuntimeKind.ChrootNg -> PluginScriptLaunch.rootfsChrootNg(base, files, script)
            else -> null
        }
    }
}
