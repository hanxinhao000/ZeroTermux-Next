package dev.zerotermux.environment.data

import android.content.Context
import dev.zerotermux.environment.Distribution
import dev.zerotermux.environment.EnvironmentSnapshot
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.PluginRuntimeRef
import dev.zerotermux.environment.RootfsSource
import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.environment.TerminalSession
import dev.zerotermux.environment.label
import dev.zerotermux.plugins.PluginServices
import dev.zerotermux.plugins.data.PluginHosts
import dev.zerotermux.plugins.data.PluginRuntime
import dev.zerotermux.runtime.data.runtimePaths
import dev.zerotermux.terminal.data.RealSessions
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/**
 * The one [EnvironmentBackend] the app sees: it forwards every call to the mock while the
 * debug page's "mock data" switch is on and to the real backend while it is off. Both share
 * the same preference file for user-created environment records, so environments created in
 * one mode are still there after switching.
 *
 * [snapshot] always reports the active backend's list with `showExamples` set to the switch —
 * catalog examples, plugin entries and the debug page all key off that one flag.
 */
internal class SwitchingEnvironmentBackend(
    val mockData: MockDataSettings,
    private val mock: EnvironmentBackend,
    private val real: EnvironmentBackend,
    /**
     * Reaps session processes against the visible session lists: the active side's sessions
     * whose environment files are on the device, plus the inactive side's dormant ones.
     * Wired to `SessionHost.retainForSessions` by [create]; the lists live for the process.
     */
    private val reapSessions: (
        List<TerminalSession>,
        List<LinuxEnvironment>,
        Set<Long>,
    ) -> Unit,
    scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
) : EnvironmentBackend {

    override val snapshot: StateFlow<EnvironmentSnapshot> = combine(
        mockData.enabled,
        mock.snapshot,
        real.snapshot,
    ) { enabled, mockSnapshot, realSnapshot ->
        (if (enabled) mockSnapshot else realSnapshot).copy(showExamples = enabled)
    }.stateIn(scope, SharingStarted.Eagerly, initialSnapshot())

    /**
     * Both sides' open sessions, read in one step. The visible [snapshot] only lists the
     * active side's sessions, so the session reaper and the workspace's key sync need the
     * inactive side's too to know a hidden session — and the pty process behind it — is not
     * abandoned. One combine, not two flows: during a mock-data switch two separately updated
     * flows can briefly show the new active side with the old dormant one, and a real session
     * missing from both would lose its process.
     */
    val openSessions: StateFlow<OpenSessions> = combine(
        mockData.enabled,
        mock.snapshot,
        real.snapshot,
    ) { enabled, mockSnapshot, realSnapshot ->
        openSessionsOf(enabled, mockSnapshot, realSnapshot)
    }.stateIn(
        scope,
        SharingStarted.Eagerly,
        openSessionsOf(mockData.enabled.value, mock.snapshot.value, real.snapshot.value),
    )

    init {
        // Session processes live exactly as long as their session records do, for the whole
        // process — not just while a page is composed. The inactive side's sessions keep
        // their processes across a mock-data switch.
        scope.launch {
            openSessions.collect {
                reapSessions(it.active, it.environments, it.dormant.mapTo(HashSet()) { session -> session.id })
            }
        }
    }

    private fun openSessionsOf(
        enabled: Boolean,
        mockSnapshot: EnvironmentSnapshot,
        realSnapshot: EnvironmentSnapshot,
    ): OpenSessions {
        val (active, dormant) = if (enabled) mockSnapshot to realSnapshot else realSnapshot to mockSnapshot
        return OpenSessions(active.terminals, active.environments, dormant.terminals)
    }

    // Services only exist for real environments; the mock side has none to show.
    override val pluginServices: PluginServices? get() = real.pluginServices.takeUnless { mockData.enabled.value }

    private fun initialSnapshot(): EnvironmentSnapshot =
        (if (mockData.enabled.value) mock.snapshot.value else real.snapshot.value)
            .copy(showExamples = mockData.enabled.value)

    private fun active(): EnvironmentBackend = if (mockData.enabled.value) mock else real

    override suspend fun start(id: Long) = active().start(id)
    override fun stop(id: Long) = active().stop(id)
    override fun repair(id: Long) = active().repair(id)
    override fun openSession(id: Long): Long? = active().openSession(id)
    override fun newSession(id: Long, title: String?): Long? = active().newSession(id, title)
    override fun closeSession(sessionId: Long) = active().closeSession(sessionId)
    override fun touchSession(sessionId: Long) = active().touchSession(sessionId)
    override fun createEnvironment(
        distribution: Distribution,
        name: String,
        runtime: RuntimeKind,
        declaredRuntimes: Set<RuntimeKind>?,
        profileId: String?,
        rootfs: RootfsSource?,
        pluginRuntime: PluginRuntimeRef?,
    ): Long = active().createEnvironment(
        distribution, name, runtime, declaredRuntimes, profileId, rootfs, pluginRuntime,
    )

    override fun addTermuxEnvironment(): Long = active().addTermuxEnvironment()

    override fun resetExamples(showExamples: Boolean) {
        mockData.setEnabled(showExamples)
        // The mock keeps its own copy of the flag so its snapshot is right the moment it
        // becomes active again; the real backend has no examples to reset.
        mock.resetExamples(showExamples)
    }

    override fun rename(id: Long, name: String) = active().rename(id, name)
    override fun setRuntime(id: Long, runtime: RuntimeKind) = active().setRuntime(id, runtime)
    override fun setProfile(id: Long, profileId: String?) = active().setProfile(id, profileId)
    override fun forgetProfile(profileId: String) = active().forgetProfile(profileId)
    override suspend fun delete(id: Long): Boolean = active().delete(id)
    override suspend fun deleteAll(ids: Set<Long>): Boolean = active().deleteAll(ids)
    override suspend fun cancelInstall(id: Long) = active().cancelInstall(id)
    override fun install(id: Long) = active().install(id)
    override fun resumeInstalls() = active().resumeInstalls()
    override suspend fun availableShells(id: Long): List<String>? = active().availableShells(id)
    override suspend fun loginShell(id: Long): String? = active().loginShell(id)
    override suspend fun setLoginShell(id: Long, shell: String): Boolean = active().setLoginShell(id, shell)

    companion object {
        /** Wires both backends over the app's shared stores; the installers are singletons. */
        fun create(context: Context): SwitchingEnvironmentBackend {
            val app = context.applicationContext
            val preferences = app.getSharedPreferences("mock_environments", Context.MODE_PRIVATE)
            val mockData = MockData.settings(app)
            val chrootLeave = ChrootLeave.settings(app)
            val termux = TermuxInstalls.installer(app)
            val rootfs = RootfsInstalls.installer(app)
            val sessions = RealSessions.host(app)
            val imports = BackupImportJobs.imports(app)
            // The quick-add row names each new Termux environment after the distribution
            // label, numbered on duplicates like the creation screen's own rule.
            val termuxBaseName = app.getString(Distribution.Termux.label)
            // The mock resolves real user environments' files the same way, so it needs
            // the same paths and profile store the real backend launches with.
            val paths = runtimePaths(app)
            val profiles = RuntimeProfiles.store(app, showExamples = mockData.enabled.value)
            val mock = MockEnvironmentBackend(
                preferences, termux, rootfs, app.filesDir, imports, termuxBaseName,
                paths = paths, profiles = profiles, chrootCanLeave = chrootLeave.enabled,
            )
            val real = RealEnvironmentBackend(
                preferences = preferences,
                termux = termux,
                rootfsInstaller = rootfs,
                imports = imports,
                paths = paths,
                sessions = sessions,
                profiles = profiles,
                probe = RuntimeProbes.probe(app),
                pluginRuntime = PluginRuntime(app),
                plugins = PluginHosts.store(app).plugins,
                totalMemoryBytes = deviceTotalMemory(app),
                termuxBaseName = termuxBaseName,
                chrootCanLeave = chrootLeave.enabled,
            )
            return SwitchingEnvironmentBackend(
                mockData, mock, real,
                reapSessions = sessions::retainForSessions,
            )
        }
    }
}

/** Total RAM for the memory metric's denominator. */
private fun deviceTotalMemory(context: Context): Long {
    val manager = context.getSystemService(android.app.ActivityManager::class.java) ?: return 0L
    val info = android.app.ActivityManager.MemoryInfo()
    manager.getMemoryInfo(info)
    return info.totalMem
}

/**
 * The sessions open on both sides of [SwitchingEnvironmentBackend] at one moment: the active
 * side's sessions with its environments, and the inactive side's sessions.
 */
internal data class OpenSessions(
    val active: List<TerminalSession>,
    val environments: List<LinuxEnvironment>,
    val dormant: List<TerminalSession>,
)
