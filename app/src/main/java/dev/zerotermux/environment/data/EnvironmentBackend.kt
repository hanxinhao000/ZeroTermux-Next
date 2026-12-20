package dev.zerotermux.environment.data

import dev.zerotermux.environment.EnvironmentCreation
import dev.zerotermux.plugins.region.RegionCallOrigin
import dev.zerotermux.environment.Distribution
import dev.zerotermux.environment.EnvironmentSnapshot
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.PluginRuntimeRef
import dev.zerotermux.environment.RootfsSource
import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.plugins.PluginServices
import kotlinx.coroutines.flow.StateFlow


internal interface EnvironmentBackend {
    val snapshot: StateFlow<EnvironmentSnapshot>
    /**
     * Plugin-contributed services of running environments (doc/plugins.md, Services): live
     * states plus per-service controls.
     */
    val pluginServices: PluginServices?
    suspend fun start(id: Long)

    /**
     * Starts [id] for a flow that [origin] started. The origin decides whether other plugins'
     * `environment.start` links see the call: the AI assistant's, an MCP client's and a
     * plugin's own starts do not. Backends without region chains ignore it.
     */
    suspend fun start(id: Long, origin: RegionCallOrigin) = start(id)
    fun stop(id: Long)

    /** Stops [id] for a flow that [origin] started; see [start]. */
    fun stop(id: Long, origin: RegionCallOrigin) = stop(id)
    /** Repair mode: clears a failed start so the environment can be started again. */
    fun repair(id: Long)
    /** Returns the most recent session of the environment, creating one when none is open. */
    fun openSession(id: Long): Long?

    /** Opens a new session; [title] labels it (a plugin run's contribution title), null for plain sessions. */
    fun newSession(
        id: Long,
        title: String? = null,
        origin: RegionCallOrigin = RegionCallOrigin.Person,
        /** The session the person is on when they ask for a new one; a Termux session starts where it works. */
        fromSession: Long? = null,
    ): Long?
    fun closeSession(sessionId: Long)
    fun touchSession(sessionId: Long)

    /**
     * The program [sessionId]'s session is running right now — a fresh read, not the
     * sampler's last published running program — or null at an idle
     * prompt, without a live process. Suspending because the backend reads /proc.
     */
    suspend fun sessionRunningProgram(sessionId: Long): String?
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
     * Creates the environment [request] describes after the `environment.create` chain had its
     * say: a plugin may change the name or configuration profile, or cancel the creation
     * ([EnvironmentCreation.Blocked]), in which case nothing is added. Otherwise as
     * [createEnvironment]; backends without region chains create it as asked.
     */
    suspend fun createEnvironment(origin: RegionCallOrigin, request: EnvironmentCreateRequest): EnvironmentCreation =
        EnvironmentCreation.Created(
            createEnvironment(
                request.distribution, request.name, request.runtime, request.declaredRuntimes,
                request.profileId, request.rootfs, request.pluginRuntime,
            ),
        )

    /**
     * Adds another Termux environment — every call creates one, named like any duplicate —
     * and starts its install. Returns the new environment's id.
     */
    fun addTermuxEnvironment(): Long
    /**
     * Registers a clone of [source]'s record under [name] — same distribution, runtime,
     * declared runtimes, profile, catalog source, plugin runtime reference and os-release
     * identity; sessions, run state and lastUsedAt start fresh. Returns the new id, or
     * null when [source] is no longer a record. The clone's files are the caller's job:
     * nothing here installs or unpacks.
     */
    fun cloneEnvironment(source: LinuxEnvironment, name: String): Long?
    fun rename(id: Long, name: String)
    /** Drops the custom name, so the environment shows its distribution's name again. */
    fun clearName(id: Long)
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
