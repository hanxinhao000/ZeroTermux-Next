package dev.zerotermux.environment.data

import android.content.SharedPreferences
import androidx.core.content.edit
import dev.zerotermux.environment.FIRST_USER_ENVIRONMENT_ID
import dev.zerotermux.environment.Distribution
import dev.zerotermux.environment.EnvironmentFailure
import dev.zerotermux.environment.EnvironmentRecordsFailure
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import dev.zerotermux.common.DAY
import dev.zerotermux.common.HOUR
import dev.zerotermux.common.MINUTE
import dev.zerotermux.common.RepairMode
import dev.zerotermux.common.deleteTree
import dev.zerotermux.common.plainText
import dev.zerotermux.environment.EnvironmentSnapshot
import dev.zerotermux.environment.EnvironmentStatus
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.OsReleaseInfo
import dev.zerotermux.environment.PluginRuntimeRef
import dev.zerotermux.environment.RootfsInstall
import dev.zerotermux.environment.RootfsSource
import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.environment.RuntimeSupport
import dev.zerotermux.environment.TerminalSession
import dev.zerotermux.environment.cardStatus
import dev.zerotermux.environment.profileFor
import dev.zerotermux.environment.switchableRuntimes
import dev.zerotermux.plugins.PluginServices
import dev.zerotermux.runtime.RuntimePaths
import dev.zerotermux.runtime.TERMUX_PREFIX
import java.io.File


internal interface EnvironmentBackend {
    val snapshot: StateFlow<EnvironmentSnapshot>
    /**
     * Plugin-contributed services of running environments (doc/plugins.md, Services): live
     * states plus per-service controls. Null where plugins cannot run — the mock backend.
     */
    val pluginServices: PluginServices?
    suspend fun start(id: Long)
    fun stop(id: Long)
    /** Repair mode: clears a failed start so the environment can be started again. */
    fun repair(id: Long)
    /** Returns the most recent session of the environment, creating one when none is open. */
    fun openSession(id: Long): Long?

    /** Opens a new session; [title] labels it (a plugin run's contribution title), null for plain sessions. */
    fun newSession(id: Long, title: String? = null): Long?
    fun closeSession(sessionId: Long)
    fun touchSession(sessionId: Long)
    fun createEnvironment(
        distribution: Distribution,
        name: String,
        runtime: RuntimeKind,
        declaredRuntimes: Set<RuntimeKind>?,
        profileId: String?,
        rootfs: RootfsSource?,
        pluginRuntime: PluginRuntimeRef? = null,
    ): Long
    /**
     * Adds another Termux environment — every call creates one, named like any duplicate —
     * and starts its install. Returns the new environment's id.
     */
    fun addTermuxEnvironment(): Long
    fun resetExamples(showExamples: Boolean)
    fun rename(id: Long, name: String)
    /**
     * Moves a rootfs environment to another rootfs runtime; both use the same files. A running
     * environment is stopped first — its sessions end — while an idle one's stay open and
     * simply launch under the new runtime. The targets are [RuntimeKind.switchableRuntimes]
     * for the environment's current runtime and the debug switch: chroot moves back to
     * PRoot or chroot-ng only while that switch is on, and only once the rootfs's owners
     * have been handed back to the app through su — a refused or failed handback changes
     * nothing. Returns false when the switch could not happen.
     */
    fun setRuntime(id: Long, runtime: RuntimeKind): Boolean
    /** Points an environment at a runtime profile; null goes back to its runtime's default. */
    fun setProfile(id: Long, profileId: String?)
    /** A deleted profile's environments go back to their runtime's default. */
    fun forgetProfile(profileId: String)
    /** Suspending because a real delete may have to unmount a chroot rootfs first. */
    suspend fun delete(id: Long): Boolean
    suspend fun deleteAll(ids: Set<Long>): Boolean
    /** Stops [id]'s file install, keeping partial progress for a later resume. */
    suspend fun cancelInstall(id: Long)
    /**
     * Starts (or resumes) the environment's file install — the only path that runs one.
     * [start] never installs: an environment whose files are not all on disk is not
     * startable, and the card offers this instead.
     */
    fun install(id: Long)
    /**
     * The app entered the foreground: resume the installs a killed process left
     * interrupted and undo whatever else it orphaned (chroot mounts). Kept out of
     * the backend's constructor because the backend may be built by the documents
     * provider while the process is in the background, where a foreground service
     * cannot start. Repair mode leaves them alone, and a recorded failure waits for
     * the explicit [install] retry.
     */
    fun resumeInstalls()

    /**
     * The guest-absolute shells [id]'s sessions may start with; null where the runtime
     * offers no choice — AVF and plugin runtimes — which is how the interface says
     * "unsupported" (the details page hides the picker on null). An empty list means
     * the runtime supports a choice but found no shell to offer.
     */
    suspend fun availableShells(id: Long): List<String>?

    /**
     * The shell [id]'s next session starts, guest-absolute; null like [availableShells].
     */
    suspend fun loginShell(id: Long): String?

    /**
     * Points [id]'s future sessions at [shell], which must come from [availableShells];
     * a running environment picks the change up from its next session. False when the
     * runtime is unsupported, the environment is gone, the shell is not listed, or the
     * write failed.
     */
    suspend fun setLoginShell(id: Long, shell: String): Boolean
}

/** Debug switch: example environments refuse a default-shell change, as a failed write would. */
internal val loginShellSaveFails = kotlinx.coroutines.flow.MutableStateFlow(false)

internal class MockEnvironmentBackend(
    private val preferences: SharedPreferences,
    private val termux: TermuxInstaller,
    private val rootfsInstaller: RootfsInstaller,
    private val filesDir: File,
    private val imports: BackupImports? = null,
    /** The name a new Termux environment starts with before numbering; resolved once by the caller. */
    private val termuxBaseName: String = "Termux",
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    /** Same stores the real backend gets; null in tests, where the elevated write cannot run. */
    private val paths: RuntimePaths? = null,
    private val profiles: RuntimeProfileStore? = null,
    /** The debug switch letting chroot environments move back to PRoot or chroot-ng. */
    private val chrootCanLeave: StateFlow<Boolean> = MutableStateFlow(false),
) : EnvironmentBackend {
    init {
        // The legacy termux_enabled flag becomes a normal record and its files-root
        // directories move under that id's directory before the records are read.
        migrateTermuxEnvironment(preferences, filesDir)
    }

    private val loadedAt = System.currentTimeMillis()
    private val initial = listOf(
        LinuxEnvironment(
            1, Distribution.Debian, RuntimeKind.PRoot, "12.4 GB", EnvironmentStatus.Running,
            startedAt = loadedAt - 42 * MINUTE, lastUsedAt = loadedAt - 6 * MINUTE,
            osRelease = OsReleaseInfo("debian", listOf("debian")),
        ),
        // Refers to the example "dev" profile, so editing a profile shared by environments can be tried.
        LinuxEnvironment(
            2, Distribution.Ubuntu, RuntimeKind.PRoot, "4.8 GB", EnvironmentStatus.Stopped,
            lastUsedAt = loadedAt - 3 * DAY, profileId = RuntimeProfileStore.EXAMPLE_DEVELOPMENT,
            osRelease = OsReleaseInfo("ubuntu", listOf("debian", "ubuntu")),
        ),
        // Example of a failed start, of a renamed environment and of one that runs on chroot-ng.
        LinuxEnvironment(
            0, Distribution.Alpine, RuntimeKind.ChrootNg, "96 MB", EnvironmentStatus.Failed,
            customName = "alpine-ci", lastUsedAt = loadedAt - 5 * DAY,
            osRelease = OsReleaseInfo("alpine"),
        ),
        LinuxEnvironment(
            3, Distribution.Termux, RuntimeKind.Termux, "820 MB", EnvironmentStatus.Ready,
            lastUsedAt = loadedAt - 26 * HOUR, osRelease = OsReleaseInfo.TERMUX,
        ),
    )
    private val exampleTerminals = listOf(
        TerminalSession(1, 1, 1, "~/projects/zerotermux-next", "./gradlew assembleDebug", loadedAt - 6 * MINUTE),
        TerminalSession(2, 1, 2, "~", "htop", loadedAt - 31 * MINUTE, runningProgram = "htop"),
    )
    /**
     * Example rows have no files on disk, so their shell state is canned: the current
     * shell plus the picker's choices, varied so every state the interface can show is
     * visible — a default, a customized rootfs choice and a Termux one. setLoginShell
     * edits the in-memory override like rename edits the row; resetExamples drops it.
     */
    private data class ExampleShells(val current: String, val choices: List<String>)

    private val exampleShells = mapOf(
        0L to ExampleShells("/bin/sh", listOf("/bin/sh", "/bin/ash", "/bin/bash")),
        1L to ExampleShells("/bin/zsh", listOf("/bin/bash", "/bin/zsh", "/bin/dash", "/bin/sh")),
        2L to ExampleShells("/bin/bash", listOf("/bin/bash", "/bin/sh")),
        3L to ExampleShells(
            "$TERMUX_PREFIX/bin/zsh",
            listOf("$TERMUX_PREFIX/bin/bash", "$TERMUX_PREFIX/bin/zsh", "$TERMUX_PREFIX/bin/fish"),
        ),
    )
    private val exampleShellOverrides = mutableMapOf<Long, String>()
    private val nextSessionId = java.util.concurrent.atomic.AtomicLong(100L)

    private val loadedRecords = readEnvironmentRecords(preferences)
    private val recordsFailure = (loadedRecords as? EnvironmentRecords.Unreadable)
        ?.let { EnvironmentRecordsFailure.Unreadable }
    private val savedEnvironments = (loadedRecords as? EnvironmentRecords.Loaded)?.environments.orEmpty()
    private val examplesEnabled = preferences.getBoolean("examples", false)
    private val state = MutableStateFlow(
        EnvironmentSnapshot(
            environments = visibleBuiltIns(examplesEnabled) +
                savedEnvironments.map(::withInstallState),
            terminals = if (examplesEnabled) exampleTerminals else emptyList(),
            showExamples = examplesEnabled,
            recordsFailure = recordsFailure,
        ),
    )
    override val snapshot: StateFlow<EnvironmentSnapshot> = state
    override val pluginServices: PluginServices? get() = null
    private val nextId = java.util.concurrent.atomic.AtomicLong(
        maxOf(
            preferences.getLong("next_environment_id", FIRST_USER_ENVIRONMENT_ID),
            (savedEnvironments.maxOfOrNull { it.id } ?: (FIRST_USER_ENVIRONMENT_ID - 1L)) + 1L,
        ),
    )
    private var generation = 0L

    init {
        // The install state drives each environment's card status; a process restart
        // mid-install resumes it because the installer keeps its staged files, and
        // unfinished ones resume via resumeInstalls once the app is really in front.
        scope.launch { termux.states.collect { fillMissingOsRelease(); applyInstallStates() } }
        scope.launch { rootfsInstaller.states.collect { fillMissingOsRelease(); applyInstallStates() } }
        // A backup restore reads as the Termux environment's install while it runs.
        imports?.let { jobs ->
            scope.launch { jobs.states.collect { fillMissingOsRelease(); applyInstallStates() } }
        }
    }

    override suspend fun cancelInstall(id: Long) {
        val env = state.value.environments.find { it.id == id } ?: return
        when {
            env.isNativeTermux -> {
                // A backup restore replaces the prefix; both jobs write the same files.
                termux.cancelAndWait(id)
                imports?.cancelAndWait(id)
            }
            env.rootfs != null -> rootfsInstaller.cancelAndWait(id)
        }
    }

    override fun resumeInstalls() {
        // Repair mode leaves every install alone: resuming one is exactly what a broken
        // setup must not do, and the flag was set from the launch intent before this ran.
        if (RepairMode.requested) return
        // Only an install the last process left mid-run resumes by itself, through the
        // same install() a manual retry uses; a recorded failure waits for that retry.
        state.value.environments
            .filter { it.rootfs != null }
            .filter { rootfsInstaller.stateOf(it.id) is RootfsInstall.Interrupted }
            .forEach { install(it.id) }
        state.value.environments
            .filter { it.isNativeTermux }
            .filter { termux.stateOf(it.id) !is TermuxInstaller.State.Failed }
            .forEach { install(it.id) }
    }

    // -- login shell ---------------------------------------------------------

    override suspend fun availableShells(id: Long): List<String>? {
        val env = state.value.environments.find { it.id == id } ?: return null
        if (!env.isUserCreated) return exampleShells[env.id]?.choices
        return environmentAvailableShells(filesDir, env, profiles?.profiles?.value?.profileFor(env))
    }

    override suspend fun loginShell(id: Long): String? {
        val env = state.value.environments.find { it.id == id } ?: return null
        if (!env.isUserCreated) {
            return exampleShellOverrides[env.id] ?: exampleShells[env.id]?.current
        }
        return environmentLoginShell(filesDir, env, profiles?.profiles?.value?.profileFor(env))
    }

    override suspend fun setLoginShell(id: Long, shell: String): Boolean {
        val env = state.value.environments.find { it.id == id } ?: return false
        if (!env.isUserCreated) {
            val choices = exampleShells[env.id]?.choices ?: return false
            if (shell !in choices || loginShellSaveFails.value) return false
            exampleShellOverrides[env.id] = shell
            return true
        }
        return environmentSetLoginShell(
            filesDir, paths, env, profiles?.profiles?.value?.profileFor(env), shell,
        )
    }

    override fun install(id: Long) {
        val env = state.value.environments.find { it.id == id } ?: return
        when {
            env.isNativeTermux -> if (imports?.importing(id) != true) termux.install(id)
            env.rootfs != null -> rootfsInstaller.install(env)
        }
    }

    override suspend fun start(id: Long) {
        val environment = state.value.environments.find { it.id == id } ?: return
        if (environment.isNativeTermux) {
            if (environment.status in setOf(EnvironmentStatus.Stopped, EnvironmentStatus.Failed, EnvironmentStatus.Ready)) {
                termux.install(id)
            }
            return
        }
        // An unfinished install is not startable; install() is the only path that resumes it.
        if (environment.rootfs != null && !rootfsInstaller.installed(environment)) return
        if (environment.status !in setOf(EnvironmentStatus.Stopped, EnvironmentStatus.Failed)) return
        val currentGeneration = generation
        setStatus(id, EnvironmentStatus.Starting)
        delay(1100)
        // A preview reset can restore a row with the same ID while this start is pending.
        if (id < FIRST_USER_ENVIRONMENT_ID && currentGeneration != generation) return

        // The runtime is checked again at every start: root can be revoked and a device updated.
        val support = MockRuntimeProbe.checks().of(environment.runtime)
        if (support != RuntimeSupport.Supported) {
            update(id) { it.copy(status = EnvironmentStatus.Failed, failure = EnvironmentFailure.RuntimeCheck(support)) }
            return
        }
        if (MockRuntimeProbe.notResponding.value) {
            update(id) { it.copy(status = EnvironmentStatus.Failed, failure = null) }
        } else {
            update(id) { it.copy(status = EnvironmentStatus.Running, startedAt = System.currentTimeMillis(), failure = null) }
        }
    }

    override fun repair(id: Long) {
        val environment = state.value.environments.find { it.id == id } ?: return
        if (environment.status != EnvironmentStatus.Failed) return
        when {
            // The example Termux row is not a real install, so only user records retry.
            environment.isNativeTermux -> termux.install(id)
            environment.rootfs != null -> rootfsInstaller.reset(id)
        }
        update(id) { it.copy(status = EnvironmentStatus.Stopped, failure = null) }
    }

    override fun stop(id: Long) {
        state.update { current ->
            current.copy(
                environments = current.environments.map {
                    if (it.id == id && it.status == EnvironmentStatus.Running) {
                        it.copy(status = EnvironmentStatus.Stopped, startedAt = null)
                    } else {
                        it
                    }
                },
                terminals = current.terminals.filterNot { it.environmentId == id },
            )
        }
    }

    override fun openSession(id: Long): Long? {
        val existing = state.value.terminalsOf(id).firstOrNull() ?: return newSession(id)
        touchSession(existing.id)
        return existing.id
    }

    override fun newSession(id: Long, title: String?): Long? {
        var created: TerminalSession? = null
        state.update { current ->
            // A retried CAS attempt must not leak the previous attempt's session.
            created = null
            val environment = current.environments.find { it.id == id }
            if (environment == null ||
                environment.status !in setOf(EnvironmentStatus.Running, EnvironmentStatus.Ready)
            ) {
                return@update current
            }
            val now = System.currentTimeMillis()
            val number = (current.terminals.filter { it.environmentId == id }
                .maxOfOrNull { it.number } ?: 0) + 1
            val session = TerminalSession(nextSessionId.getAndIncrement(), id, number, "~", null, now, title = title)
            created = session
            current.copy(
                terminals = current.terminals + session,
                environments = current.environments.map {
                    if (it.id == id) it.copy(lastUsedAt = now) else it
                },
            )
        }
        // lastUsedAt is part of the saved record, so using an environment persists like the
        // real backend's markUsed does.
        created?.let { session ->
            if (session.environmentId >= FIRST_USER_ENVIRONMENT_ID) persistLastUsed()
        }
        return created?.id
    }

    override fun closeSession(sessionId: Long) {
        state.update { current ->
            current.copy(terminals = current.terminals.filterNot { it.id == sessionId })
        }
    }

    override fun touchSession(sessionId: Long) {
        var touchedUserEnvironment = false
        state.update { current ->
            val session = current.terminals.find { it.id == sessionId } ?: return@update current
            val now = System.currentTimeMillis()
            touchedUserEnvironment = session.environmentId >= FIRST_USER_ENVIRONMENT_ID
            current.copy(
                terminals = current.terminals.map {
                    if (it.id == sessionId) it.copy(lastActiveAt = now) else it
                },
                environments = current.environments.map {
                    if (it.id == session.environmentId) it.copy(lastUsedAt = now) else it
                },
            )
        }
        if (touchedUserEnvironment) persistLastUsed()
    }

    private fun persistLastUsed() {
        persistEnvironmentRecords(preferences, state.value.environments, nextId.get(), recordsFailure)
    }

    override fun createEnvironment(
        distribution: Distribution,
        name: String,
        runtime: RuntimeKind,
        declaredRuntimes: Set<RuntimeKind>?,
        profileId: String?,
        rootfs: RootfsSource?,
        pluginRuntime: PluginRuntimeRef?,
    ): Long {
        val name = name.plainText()
        val environment = newEnvironmentRecord(nextId.getAndIncrement(), distribution)
            .copy(
                customName = name.trim().ifBlank { null },
                runtime = runtime,
                declaredRuntimes = declaredRuntimes,
                profileId = profileId,
                rootfs = rootfs,
                pluginRuntime = pluginRuntime,
                // Termux's identity is fixed; a rootfs environment's is read when its files land.
                osRelease = if (runtime == RuntimeKind.Termux) OsReleaseInfo.TERMUX else null,
            )
        state.update { current -> current.copy(environments = current.environments + environment) }
        persistEnvironmentRecords(preferences, state.value.environments, nextId.get(), recordsFailure)
        // A catalog package's install starts with its environment; example packages pass null.
        if (rootfs != null) rootfsInstaller.install(environment)
        // install() can already be done and a new Termux record already reads Idle; the
        // states collector only applies it on its next dispatch, so apply it now — the
        // real backend's refresh() does the same.
        applyInstallStates()
        return environment.id
    }

    override fun addTermuxEnvironment(): Long {
        // Every call adds another Termux environment, numbered like any duplicate name;
        // the install itself is idempotent per environment, so it runs right away.
        val id = createEnvironment(
            Distribution.Termux, uniqueTermuxName(state.value.environments, termuxBaseName),
            RuntimeKind.Termux, null, null, null, null,
        )
        termux.install(id)
        // Same as createEnvironment: apply the install state now, not on the collector's
        // next dispatch.
        applyInstallStates()
        return id
    }

    override fun resetExamples(showExamples: Boolean) {
        generation++
        state.update { current ->
            current.copy(
                environments = visibleBuiltIns(showExamples) +
                    current.environments.filter { it.isUserCreated },
                // Both directions keep the same sessions: user environments' — including a
                // real Termux environment's, whose id is an ordinary record id now.
                terminals = (if (showExamples) exampleTerminals else emptyList()) +
                    current.terminals.filter { it.environmentId >= FIRST_USER_ENVIRONMENT_ID },
                showExamples = showExamples,
            )
        }
        preferences.edit { putBoolean("examples", showExamples) }
        exampleShellOverrides.clear()
    }

    override fun rename(id: Long, name: String) {
        val normalized = normalizedName(name) ?: return
        var found: LinuxEnvironment? = null
        var updated: List<LinuxEnvironment>? = null
        state.update { current ->
            // A retried CAS attempt must not leak the previous attempt's result.
            found = null
            updated = null
            val environment = current.environments.find { it.id == id && it.canRename }
                ?: return@update current
            found = environment
            val list = current.environments.map { if (it.id == id) it.copy(customName = normalized) else it }
            updated = list
            current.copy(environments = list)
        }
        val environment = found ?: return
        val environments = updated ?: return
        // Example rows live in memory only; user records persist as before.
        if (environment.isUserCreated) {
            persistEnvironmentRecords(preferences, environments, nextId.get(), recordsFailure)
        }
    }

    override fun setRuntime(id: Long, runtime: RuntimeKind): Boolean {
        var switched = false
        var persisted: List<LinuxEnvironment>? = null
        var exampleEdit = false
        state.update { current ->
            // A retried CAS attempt must not leak the previous attempt's result.
            switched = false
            persisted = null
            exampleEdit = false
            val environment = current.environments.find { it.id == id } ?: return@update current
            if (!runtime.rootfs || !environment.runtime.rootfs || environment.runtime == runtime ||
                environment.status == EnvironmentStatus.Starting ||
                runtime !in environment.runtime.switchableRuntimes(chrootCanLeave.value)
            ) {
                return@update current
            }
            // A running environment stops first — its sessions end — while an idle one's
            // stay open and simply launch under the new runtime.
            val running = environment.status == EnvironmentStatus.Running
            val updated = current.environments.map {
                if (it.id == id) {
                    it.copy(
                        runtime = runtime,
                        // A profile belongs to one runtime, so a new runtime starts from its
                        // default; a failure recorded against the old runtime does not follow.
                        profileId = null,
                        status = if (running || it.status == EnvironmentStatus.Failed) {
                            EnvironmentStatus.Stopped
                        } else {
                            it.status
                        },
                        startedAt = if (running) null else it.startedAt,
                        failure = null,
                    )
                } else {
                    it
                }
            }
            switched = true
            persisted = updated
            exampleEdit = !environment.isUserCreated
            current.copy(
                environments = updated,
                terminals = if (running) {
                    current.terminals.filterNot { it.environmentId == id }
                } else {
                    current.terminals
                },
            )
        }
        if (!switched) return false
        val updated = persisted ?: return false
        // Example rows live in memory only; user records persist as before.
        if (!exampleEdit) {
            persistEnvironmentRecords(preferences, updated, nextId.get(), recordsFailure)
        }
        return true
    }

    override fun setProfile(id: Long, profileId: String?) {
        var found: LinuxEnvironment? = null
        state.update { current ->
            // A retried CAS attempt must not leak the previous attempt's result.
            found = null
            val environment = current.environments.find { it.id == id } ?: return@update current
            found = environment
            current.copy(
                environments = current.environments.map {
                    if (it.id == id) it.copy(profileId = profileId) else it
                },
            )
        }
        val environment = found ?: return
        // Example rows live in memory only; user records persist as before.
        if (environment.isUserCreated) {
            persistEnvironmentRecords(preferences, state.value.environments, nextId.get(), recordsFailure)
        }
    }

    override fun forgetProfile(profileId: String) {
        state.value.environments.filter { it.profileId == profileId }.forEach { setProfile(it.id, null) }
    }

    override suspend fun delete(id: Long): Boolean = deleteAll(setOf(id))

    override suspend fun deleteAll(ids: Set<Long>): Boolean {
        val current = state.value
        val eligible = current.environments.filter { it.id in ids && it.canDelete }
        if (ids.isEmpty() || eligible.size != ids.size) return false
        // Stop installs still writing into these directories and wait for them to drain;
        // the cancelled jobs keep their partial files, which the delete then removes.
        for (env in eligible) {
            when {
                env.isNativeTermux -> {
                    termux.cancelAndWait(env.id)
                    imports?.cancelAndWait(env.id)
                }
                env.rootfs != null -> rootfsInstaller.cancelAndWait(env.id)
            }
        }
        // Files go first like the real backend: the record drops only when every directory
        // is really gone, so a failed delete stays listed and retryable. A Termux
        // environment's files sit in the same environments/<id> directory as any other.
        val deleted = withContext(Dispatchers.IO) {
            ids.all { id ->
                deleteTree(File(filesDir, "environments/$id").toPath())
            }
        }
        if (!deleted) return false
        val remaining = current.environments.filterNot { it.id in ids }
        persistEnvironmentRecords(preferences, remaining, nextId.get(), recordsFailure)
        state.value = current.copy(
            environments = remaining,
            terminals = current.terminals.filterNot { it.environmentId in ids },
        )
        return true
    }

    private fun setStatus(id: Long, status: EnvironmentStatus) = update(id) { it.copy(status = status) }

    private fun update(id: Long, change: (LinuxEnvironment) -> LinuxEnvironment) {
        state.update { current ->
            current.copy(environments = current.environments.map { if (it.id == id) change(it) else it })
        }
    }

    private fun visibleBuiltIns(showExamples: Boolean): List<LinuxEnvironment> =
        if (showExamples) initial else emptyList()

    /**
     * The real Termux environment is a user record like any other; the built-in id-3
     * example shares its runtime but is fake data, so only user-created rows follow the
     * real install state.
     */
    private val LinuxEnvironment.isNativeTermux: Boolean
        get() = isUserCreated && runtime == RuntimeKind.Termux

    /**
     * The install state drives the environment's card status and its [LinuxEnvironment.install],
     * like the real backend's: a native Termux environment follows its bootstrap install, any
     * other environment with a rootfs follows the catalog install, and the rest have none.
     */
    private fun withInstallState(env: LinuxEnvironment): LinuxEnvironment {
        val install = when {
            env.isNativeTermux -> {
                // A backup restore owns the prefix while it runs; the card reads it like an install.
                when (val import = imports?.stateOf(env.id)) {
                    is RootfsInstall.Installing, is RootfsInstall.Failed -> import
                    else -> termux.stateOf(env.id).toRootfsInstall()
                }
            }
            env.rootfs != null -> rootfsInstaller.stateOf(env.id)
            else -> return env
        }
        // A running environment's status is its own; the install state only fills the field.
        if (env.status == EnvironmentStatus.Running) return env.copy(install = install)
        val onDisk = if (env.isNativeTermux) {
            termux.installed(env.id)
        } else {
            rootfsInstaller.installed(env)
        }
        val (status, failure) = install.cardStatus(onDisk, EnvironmentStatus.Ready to null)
        return env.copy(status = status, failure = failure, install = install)
    }

    private fun applyInstallStates() {
        state.update { current ->
            val updated = current.environments.map(::withInstallState)
            if (updated != current.environments) current.copy(environments = updated) else current
        }
    }

    /**
     * Same one-time os-release fill as the real backend: records saved before the field
     * existed get it once their files are on disk; records that carry a value are skipped.
     */
    private fun fillMissingOsRelease() {
        val filled = state.value.environments
            .filter { it.osRelease == null }
            .mapNotNull { env -> environmentOsRelease(filesDir, env)?.let { env.id to it } }
            .toMap()
        if (filled.isEmpty()) return
        state.update { current ->
            current.copy(
                environments = current.environments.map {
                    filled[it.id]?.let { os -> it.copy(osRelease = os) } ?: it
                },
            )
        }
        persistEnvironmentRecords(preferences, state.value.environments, nextId.get(), recordsFailure)
    }
}
