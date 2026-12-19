package dev.zerotermux.plugins.data

import android.util.Log
import dev.zerotermux.common.RepairMode
import dev.zerotermux.environment.EnvironmentSnapshot
import dev.zerotermux.environment.EnvironmentStatus
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.RuntimeProfile
import dev.zerotermux.environment.profileFor
import dev.zerotermux.plugins.InstalledPlugin
import dev.zerotermux.plugins.PluginServiceEntry
import dev.zerotermux.plugins.PluginServiceKey
import dev.zerotermux.plugins.PluginServiceState
import dev.zerotermux.plugins.PluginScriptEvent
import dev.zerotermux.plugins.PluginServices
import dev.zerotermux.plugins.ServiceContribution
import dev.zerotermux.plugins.openablePluginUri
import dev.zerotermux.plugins.serviceSpecsFor
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** `service.start`'s response deadline: the same bound `runtime.start` gets. */
internal const val SERVICE_START_RESPONSE_TIMEOUT_MS = 120_000L

/** `service.stop`'s bound: a graceful hint; the process tree is killed after it regardless. */
internal const val SERVICE_STOP_TIMEOUT_MS = 30_000L

/**
 * The script calls [PluginServiceManager] needs; [PluginRuntime] implements it for real
 * runs and tests substitute a fake.
 */
internal interface PluginServiceBackend {
    fun supportsScripts(environment: LinuxEnvironment): Boolean

    /** `service.start`: answers once, then the process stays alive and reports events. */
    suspend fun startService(
        plugin: InstalledPlugin,
        environment: LinuxEnvironment,
        profile: RuntimeProfile?,
        service: ServiceContribution,
        onEvent: (PluginScriptEvent) -> Unit,
    ): PluginRuntimeCall

    /** `service.stop`: the script's chance to shut down before its tree is killed. */
    suspend fun stopService(
        plugin: InstalledPlugin,
        environment: LinuxEnvironment,
        profile: RuntimeProfile?,
        service: ServiceContribution,
    )
}

/**
 * The services a running environment's enabled plugins contribute (doc/plugins.md,
 * Services). Desired instances are recomputed whenever the environment or plugin list
 * changes: a service starts once its environment reports Running and its script-hosting
 * runtime has real files; it stops when the environment stops — [stopEnvironment] runs
 * `service.stop` first, then kills the process tree — when the plugin is disabled or
 * removed, or when its script or profile changes (stop, then start again).
 *
 * A service whose process exits on its own is marked stopped — Failed on a non-zero exit —
 * and suppressed until the person restarts it or the environment starts again; a start
 * that fails or is refused is suppressed the same way. Repair mode never starts services
 * and ends the ones already running.
 */
internal class PluginServiceManager(
    private val backend: PluginServiceBackend,
    private val plugins: StateFlow<List<InstalledPlugin>>,
    private val environments: StateFlow<EnvironmentSnapshot>,
    private val profiles: StateFlow<List<RuntimeProfile>>,
    private val scope: CoroutineScope,
    /** Returns once the plugin store's first scan has published [plugins]. */
    private val pluginsLoaded: suspend () -> Unit,
) : PluginServices {

    private val mutex = Mutex()

    /** Live or starting service instances keyed like the published states. */
    private val instances = HashMap<PluginServiceKey, Instance>()

    /** Keys that must not auto-start while their environment keeps running. */
    private val suppressed = HashSet<PluginServiceKey>()

    /** Environments mid-stop: their services shut down on purpose and must not restart. */
    private val stoppingEnvs = HashSet<Long>()

    private val _states = MutableStateFlow<Map<PluginServiceKey, PluginServiceState>>(emptyMap())
    override val states: StateFlow<Map<PluginServiceKey, PluginServiceState>> = _states.asStateFlow()

    init {
        scope.launch {
            // Before the first scan the list is empty and would read as "every service removed".
            pluginsLoaded()
            combine(environments, plugins) { snapshot, installed -> snapshot to installed }
                .collect { (snapshot, installed) -> reconcile(snapshot, installed) }
        }
    }

    override fun servicesFor(environment: LinuxEnvironment): List<PluginServiceEntry> =
        plugins.value.serviceSpecsFor(environment, profiles.value.profileFor(environment)).map { spec ->
            PluginServiceEntry(
                key = PluginServiceKey(environment.id, spec.plugin.id, spec.service.id),
                plugin = spec.plugin,
                service = spec.service,
            )
        }

    override suspend fun stop(key: PluginServiceKey) {
        val instance = mutex.withLock {
            // Only a live instance earns the suppression: stopping a service that is
            // already down must not keep it from auto-starting later.
            instances.remove(key)?.also { suppressed += key }
        } ?: return
        stopInstance(instance)
    }

    override suspend fun restart(key: PluginServiceKey) {
        val old = mutex.withLock {
            suppressed -= key
            instances.remove(key)
        }
        old?.let { stopInstance(it) }
        val wanted = wantFor(key) ?: return
        mutex.withLock {
            // A reconcile that landed meanwhile already runs an instance for the key.
            if (key in instances) return
            instances[key] = wanted
            wanted.job = scope.launch { startInstance(wanted) }
        }
    }

    override suspend fun stopEnvironment(environment: LinuxEnvironment) {
        val removed = mutex.withLock {
            stoppingEnvs += environment.id
            val keys = instances.keys.filter { it.environmentId == environment.id }
            keys.mapNotNull { instances.remove(it) }
        }
        // service.stop and the tree kill run together; the environment teardown waits
        // for this call before it takes the session trees down.
        coroutineScope {
            removed.map { instance -> async { stopInstance(instance) } }.forEach { it.await() }
        }
    }

    // -- reconcile ---------------------------------------------------------

    /**
     * Diffs the desired service set against the live instances and applies the difference:
     * stops run outside the lock, starts get their own coroutine each. Everything that can
     * suspend — script calls, state writes — happens after the lock is released.
     */
    private suspend fun reconcile(snapshot: EnvironmentSnapshot, installed: List<InstalledPlugin>) {
        val (stops, restarts, starts) = mutex.withLock {
            val envById = snapshot.environments.associateBy { it.id }
            // Leaving Running ends suppression and stop-in-progress for the environment.
            suppressed.removeAll { envById[it.environmentId]?.status != EnvironmentStatus.Running }
            stoppingEnvs.removeAll { envById[it]?.status != EnvironmentStatus.Running }
            // States of environments that no longer exist go away with them.
            _states.update { states -> states.filterKeys { it.environmentId in envById } }

            val desired = LinkedHashMap<PluginServiceKey, Instance>()
            if (!RepairMode.requested) {
                for (env in snapshot.environments) {
                    if (env.status != EnvironmentStatus.Running || env.id in stoppingEnvs) continue
                    if (!backend.supportsScripts(env)) continue
                    val profile = profiles.value.profileFor(env)
                    for (spec in installed.serviceSpecsFor(env, profile)) {
                        val key = PluginServiceKey(env.id, spec.plugin.id, spec.service.id)
                        if (key in suppressed) continue
                        desired[key] = Instance(key, env, spec.plugin, spec.service, profile, spec.plugin.manifest.version)
                    }
                }
            }

            val stops = mutableListOf<Instance>()
            val restarts = mutableListOf<Pair<Instance, Instance>>()
            val starts = mutableListOf<Instance>()
            // Services that fell out of the desired set — environment stopped, plugin
            // disabled or removed, repair mode — end here; service.stop runs before their
            // trees are killed.
            val gone = instances.keys.filter { it !in desired }
            gone.forEach { key -> instances.remove(key)?.let(stops::add) }
            for ((key, wanted) in desired) {
                val current = instances[key]
                when {
                    current == null -> {
                        instances[key] = wanted
                        starts += wanted
                    }
                    current.pluginVersion != wanted.pluginVersion ||
                        current.service.script != wanted.service.script ||
                        current.profile != wanted.profile -> {
                        instances.remove(key)
                        stops += current
                        instances[key] = wanted
                        restarts += current to wanted
                    }
                }
            }
            Triple(stops, restarts, starts)
        }
        stops.forEach { instance -> scope.launch { stopInstance(instance) } }
        restarts.forEach { (old, wanted) ->
            wanted.job = scope.launch {
                stopInstance(old)
                startInstance(wanted)
            }
        }
        starts.forEach { instance -> instance.job = scope.launch { startInstance(instance) } }
    }

    /** The instance [key] should run right now, or null while it must stay down. */
    private fun wantFor(key: PluginServiceKey): Instance? {
        if (RepairMode.requested) return null
        val env = environments.value.environments
            .firstOrNull { it.id == key.environmentId }
            ?.takeIf { it.status == EnvironmentStatus.Running && it.id !in stoppingEnvs }
            ?: return null
        if (!backend.supportsScripts(env)) return null
        val profile = profiles.value.profileFor(env)
        val spec = plugins.value.serviceSpecsFor(env, profile)
            .firstOrNull { it.plugin.id == key.pluginId && it.service.id == key.serviceId }
            ?: return null
        return Instance(
            key = key,
            env = env,
            plugin = spec.plugin,
            service = spec.service,
            profile = profile,
            pluginVersion = spec.plugin.manifest.version,
        )
    }

    // -- instance lifecycle --------------------------------------------------

    private suspend fun startInstance(instance: Instance) {
        if (!instance.live) return
        // The instance's env snapshot predates this coroutine; the record the
        // script runs against must be fresh — for chroot the status decides
        // whether a script session may launch at all, and an environment that
        // stopped or vanished meanwhile has nothing left to own its mounts.
        val env = environments.value.environments
            .firstOrNull { it.id == instance.env.id }
        if (!instance.live || env == null || env.status != EnvironmentStatus.Running) return
        val profile = profiles.value.profileFor(env)
        _states.update { it + (instance.key to PluginServiceState.Starting) }
        val result = backend.startService(
            instance.plugin, env, profile, instance.service,
        ) { event -> onServiceEvent(instance, event) }
        if (!instance.live) {
            // Stopped while the start was in flight: nothing may stay alive.
            (result as? PluginRuntimeCall.Ready)?.call?.close()?.let { logKillFailure(it) }
            return
        }
        when (result) {
            PluginRuntimeCall.Unsupported -> failStart(instance, null)
            is PluginRuntimeCall.Failed -> failStart(instance, result.message)
            is PluginRuntimeCall.Ready -> {
                val response = result.response
                // Only the instance still registered under its key may commit: a stop or a
                // newer instance that landed meanwhile makes this process an orphan.
                val committed = mutex.withLock {
                    if (instances[instance.key] === instance) {
                        instance.call = result.call
                        true
                    } else {
                        false
                    }
                }
                if (!committed) {
                    result.call.close()?.let { logKillFailure(it) }
                    return
                }
                if (!response.ok) {
                    result.call.close()?.let { logKillFailure(it) }
                    failStart(instance, response.error ?: response.message)
                    return
                }
                _states.update {
                    it + (instance.key to PluginServiceState.Running(
                        status = instance.pendingStatus,
                        open = openablePluginUri(response.open) ?: instance.pendingOpen,
                    ))
                }
                scope.launch {
                    val exitCode = result.call.awaitExit()
                    onServiceExit(instance, exitCode)
                }
            }
        }
    }

    private suspend fun stopInstance(instance: Instance) {
        instance.live = false
        instance.job?.cancel()
        val plugin = plugins.value.firstOrNull { it.id == instance.plugin.id }
        // service.stop runs only while the environment can still host scripts and the
        // plugin still applies; either way the tree dies right after. The fresh env —
        // not the instance's snapshot — decides: a deleted environment has nothing
        // left to say goodbye to, and a chroot env that already stopped must not
        // gain a new ruri session whose mounts nobody would tear down.
        val env = environments.value.environments
            .firstOrNull { it.id == instance.env.id }
        if (env != null && plugin != null && plugin.enabled && plugin.appliesTo(env) &&
            !RepairMode.requested && backend.supportsScripts(env)
        ) {
            backend.stopService(plugin, env, profiles.value.profileFor(env), instance.service)
        }
        instance.call?.close()?.let { logKillFailure(it) }
        _states.update { it + (instance.key to PluginServiceState.NotRunning) }
    }

    private fun logKillFailure(error: IOException) {
        Log.w(TAG, "plugin service process cleanup failed", error)
    }

    private companion object {
        const val TAG = "PluginServices"
    }

    /** A start that failed or was refused stays down until restart or the next environment start. */
    private suspend fun failStart(instance: Instance, error: String?) {
        mutex.withLock {
            // The instance leaves the live set: reconcile would otherwise read it as
            // "no longer desired" and overwrite Failed with NotRunning on the next pass.
            if (instances[instance.key] === instance) instances.remove(instance.key)
            suppressed += instance.key
        }
        _states.update { it + (instance.key to PluginServiceState.Failed(error)) }
    }

    /** The service's own exit: clean means stopped, non-zero means failed; either way it stays down. */
    private suspend fun onServiceExit(instance: Instance, exitCode: Int) {
        val removed = mutex.withLock {
            if (instances[instance.key] === instance) {
                instances.remove(instance.key)
                suppressed += instance.key
                true
            } else {
                false
            }
        }
        if (!removed) return
        _states.update {
            it + (instance.key to if (exitCode == 0) {
                PluginServiceState.NotRunning
            } else {
                PluginServiceState.Failed(null, exitCode)
            })
        }
    }

    /** Event lines arrive on the script's reader thread; only Running services take them. */
    private fun onServiceEvent(instance: Instance, event: PluginScriptEvent) {
        if (!instance.live) return
        when (event) {
            is PluginScriptEvent.Status -> {
                instance.pendingStatus = event.text
                _states.update { states ->
                    val current = states[instance.key] as? PluginServiceState.Running
                        ?: return@update states
                    states + (instance.key to current.copy(status = event.text))
                }
            }
            is PluginScriptEvent.Open -> {
                val uri = openablePluginUri(event.uri) ?: return
                instance.pendingOpen = uri
                PluginOpens.emit(uri)
                _states.update { states ->
                    val current = states[instance.key] as? PluginServiceState.Running
                        ?: return@update states
                    states + (instance.key to current.copy(open = uri))
                }
            }
            is PluginScriptEvent.Progress -> Unit
        }
    }

    /** One desired or live service; [live] flips false the moment a stop begins. */
    private class Instance(
        val key: PluginServiceKey,
        val env: LinuxEnvironment,
        val plugin: InstalledPlugin,
        val service: ServiceContribution,
        val profile: RuntimeProfile?,
        val pluginVersion: String,
    ) {
        @Volatile var live = true
        @Volatile var call: PluginScriptRunner.PersistentScriptCall? = null
        @Volatile var job: Job? = null

        /** Event values that arrived before the start response; applied when it turns Running. */
        @Volatile var pendingStatus: String? = null
        @Volatile var pendingOpen: String? = null
    }
}
