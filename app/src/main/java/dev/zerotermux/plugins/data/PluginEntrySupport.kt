package dev.zerotermux.plugins.data

import android.content.Context
import dev.zerotermux.environment.Distribution
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.OsReleaseInfo
import dev.zerotermux.environment.PluginRuntimeRef
import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.environment.RuntimeProfile
import dev.zerotermux.environment.data.EnvironmentListing
import dev.zerotermux.environment.data.RuntimeProfiles
import dev.zerotermux.environment.data.environmentFilesPresent
import dev.zerotermux.environment.profileFor
import dev.zerotermux.plugins.InstalledPlugin
import dev.zerotermux.plugins.SCRIPT_HOST_RUNTIMES
import dev.zerotermux.plugins.entry.PluginEntryOffer
import dev.zerotermux.plugins.entry.PluginEntryPlan
import dev.zerotermux.plugins.entry.PluginEntryResolution
import dev.zerotermux.plugins.entry.PluginEntryTarget
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/**
 * The live inputs every entry-point consumer shares: the installed plugin list, the
 * environment list and its change signature, the runtime profiles, and the
 * script-hosting predicate. Kept in one place so the shortcut reconciler, the home
 * page and the boot runner resolve targets against exactly the same state.
 */
internal object PluginEntrySupport {

    fun plugins(context: Context): List<InstalledPlugin> =
        PluginHosts.store(context).plugins.value

    fun pluginsFlow(context: Context): StateFlow<List<InstalledPlugin>> =
        PluginHosts.store(context).plugins

    /** Whether the store is dormant for repair mode: stored targets read as held, not missing. */
    fun repairingFlow(context: Context): StateFlow<Boolean> =
        PluginHosts.store(context).repairing

    fun environments(context: Context): List<LinuxEnvironment> =
        EnvironmentListing.backend(context).snapshot.value.environments

    /**
     * Emits the environment list whenever anything [PluginEntryPlan.resolve] reads
     * about an environment could have changed: identity, distribution, runtime,
     * profile, plugin runtime and the detected OS release (which feeds
     * `environments`/`requires`). Status flips deliberately stay out — a Running
     * environment does not change whether an entry is valid.
     */
    fun environmentFlow(context: Context): Flow<List<LinuxEnvironment>> =
        EnvironmentListing.backend(context).snapshot
            .map { it.environments }
            .distinctUntilChanged { before, after ->
                before.map(::environmentSignatureOf) == after.map(::environmentSignatureOf)
            }

    fun profiles(context: Context): List<RuntimeProfile> =
        RuntimeProfiles.store(context).profiles.value

    fun profilesFlow(context: Context): StateFlow<List<RuntimeProfile>> =
        RuntimeProfiles.store(context).profiles

    /** Mirrors [PluginRuntime.supportsScripts]: a script-capable runtime with its files on disk. */
    fun canHostScripts(context: Context, environment: LinuxEnvironment): Boolean =
        environment.runtime in SCRIPT_HOST_RUNTIMES &&
            environmentFilesPresent(context.filesDir, environment)

    fun profileFor(context: Context, environment: LinuxEnvironment): RuntimeProfile? =
        RuntimeProfiles.store(context).profiles.value.profileFor(environment)

    /**
     * Resolves [target] against the current plugin, environment and profile state. Waits for
     * the store's first scan: a process a launcher shortcut or boot job started lists no
     * plugin until then, and resolving against that empty list calls a valid target missing.
     */
    suspend fun resolve(context: Context, target: PluginEntryTarget): PluginEntryResolution {
        PluginHosts.store(context).awaitLoaded()
        return PluginEntryPlan.resolve(
            target = target,
            plugins = plugins(context),
            environments = environments(context),
            canHostScripts = { canHostScripts(context, it) },
            profileFor = { profileFor(context, it) },
        )
    }

    /**
     * Every currently runnable entry target — what the "add to desktop" and home pickers
     * list. Boot targets are not offered; they are enabled through their own toggle.
     */
    fun offered(context: Context): List<PluginEntryOffer> =
        PluginEntryPlan.offered(
            plugins = plugins(context),
            environments = environments(context),
            canHostScripts = { canHostScripts(context, it) },
            profileFor = { profileFor(context, it) },
        )

    /** The fields of [LinuxEnvironment] resolution depends on, for change detection. */
    internal fun environmentSignatureOf(environment: LinuxEnvironment): EnvironmentSignature =
        EnvironmentSignature(
            id = environment.id,
            distribution = environment.distribution,
            runtime = environment.runtime,
            profileId = environment.profileId,
            pluginRuntime = environment.pluginRuntime,
            osRelease = environment.osRelease,
        )

    internal data class EnvironmentSignature(
        val id: Long,
        val distribution: Distribution,
        val runtime: RuntimeKind,
        val profileId: String?,
        val pluginRuntime: PluginRuntimeRef?,
        val osRelease: OsReleaseInfo?,
    )
}
