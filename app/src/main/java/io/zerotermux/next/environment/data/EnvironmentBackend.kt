package io.zerotermux.next.environment.data

import android.content.SharedPreferences
import androidx.core.content.edit
import io.zerotermux.next.environment.FIRST_USER_ENVIRONMENT_ID
import io.zerotermux.next.environment.Distribution
import io.zerotermux.next.environment.EnvironmentFailure
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import io.zerotermux.next.common.DAY
import io.zerotermux.next.common.HOUR
import io.zerotermux.next.common.MINUTE
import io.zerotermux.next.common.plainText
import io.zerotermux.next.environment.EnvironmentSnapshot
import io.zerotermux.next.environment.EnvironmentStatus
import io.zerotermux.next.environment.LinuxEnvironment
import io.zerotermux.next.environment.RootfsInstall
import io.zerotermux.next.environment.RootfsSource
import io.zerotermux.next.environment.RuntimeKind
import io.zerotermux.next.environment.RuntimeSupport
import io.zerotermux.next.environment.TerminalSession
import java.io.File


internal interface EnvironmentBackend {
    val snapshot: StateFlow<EnvironmentSnapshot>
    suspend fun start(id: Long)
    fun stop(id: Long)
    /** Repair mode: clears a failed start so the environment can be started again. */
    fun repair(id: Long)
    /** Returns the most recent session of the environment, creating one when none is open. */
    fun openSession(id: Long): Long?
    fun newSession(id: Long): Long?
    fun closeSession(sessionId: Long)
    fun touchSession(sessionId: Long)
    fun createEnvironment(
        distribution: Distribution,
        name: String,
        runtime: RuntimeKind,
        declaredRuntimes: Set<RuntimeKind>?,
        profileId: String?,
        rootfs: RootfsSource?,
    ): Long
    fun enableTermux(): Long
    fun resetExamples(showExamples: Boolean)
    fun rename(id: Long, name: String)
    /** Moves a stopped rootfs environment to another rootfs runtime; both use the same files. */
    fun setRuntime(id: Long, runtime: RuntimeKind)
    /** Points an environment at a runtime profile; null goes back to its runtime's default. */
    fun setProfile(id: Long, profileId: String?)
    /** A deleted profile's environments go back to their runtime's default. */
    fun forgetProfile(profileId: String)
    fun delete(id: Long): Boolean
    fun deleteAll(ids: Set<Long>): Boolean
}

internal class MockEnvironmentBackend(
    private val preferences: SharedPreferences,
    private val termux: TermuxInstaller,
    private val rootfsInstaller: RootfsInstaller,
    private val filesDir: File,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
) : EnvironmentBackend {
    private val loadedAt = System.currentTimeMillis()
    private val initial = listOf(
        LinuxEnvironment(
            1, Distribution.Debian, RuntimeKind.Avf, "12.4 GB", EnvironmentStatus.Running,
            startedAt = loadedAt - 42 * MINUTE, lastUsedAt = loadedAt - 6 * MINUTE,
        ),
        // Refers to the example "dev" profile, so editing a profile shared by environments can be tried.
        LinuxEnvironment(
            2, Distribution.Ubuntu, RuntimeKind.PRoot, "4.8 GB", EnvironmentStatus.Stopped,
            lastUsedAt = loadedAt - 3 * DAY, profileId = RuntimeProfileStore.EXAMPLE_DEVELOPMENT,
        ),
        // Example of a failed start, of a renamed environment and of one that runs on chroot-ng.
        LinuxEnvironment(
            0, Distribution.Alpine, RuntimeKind.ChrootNg, "96 MB", EnvironmentStatus.Failed,
            customName = "alpine-ci", lastUsedAt = loadedAt - 5 * DAY,
        ),
        LinuxEnvironment(
            3, Distribution.Termux, RuntimeKind.Termux, "820 MB", EnvironmentStatus.Ready,
            lastUsedAt = loadedAt - 26 * HOUR,
        ),
    )
    private val exampleTerminals = listOf(
        TerminalSession(1, 1, 1, "~/projects/zerotermux-next", "./gradlew assembleDebug", loadedAt - 6 * MINUTE),
        TerminalSession(2, 1, 2, "~", "htop", loadedAt - 31 * MINUTE, runningProgram = "htop"),
    )
    private var nextSessionId = 100L

    private val savedEnvironments = readSavedEnvironments()
    private val examplesEnabled = preferences.getBoolean("examples", false)
    private var termuxEnabled = preferences.getBoolean("termux_enabled", false)
    private val state = MutableStateFlow(
        EnvironmentSnapshot(
            environments = visibleBuiltIns(examplesEnabled) + savedEnvironments,
            terminals = if (examplesEnabled) exampleTerminals else emptyList(),
            showExamples = examplesEnabled,
        ),
    )
    override val snapshot: StateFlow<EnvironmentSnapshot> = state
    private var nextId = maxOf(
        preferences.getLong("next_environment_id", FIRST_USER_ENVIRONMENT_ID),
        (savedEnvironments.maxOfOrNull { it.id } ?: (FIRST_USER_ENVIRONMENT_ID - 1L)) + 1L,
    )
    private var generation = 0L

    init {
        // The install state drives the Termux environment's card status; a process restart
        // mid-install resumes it because the downloader keeps its partial file.
        scope.launch { termux.state.collect(::applyTermuxInstall) }
        if (termuxEnabled) termux.install()
        // Rootfs environments follow their install the same way; unfinished ones resume.
        scope.launch { rootfsInstaller.states.collect { applyRootfsInstalls() } }
        savedEnvironments.filter { it.rootfs != null }.forEach(rootfsInstaller::autoResume)
    }

    override suspend fun start(id: Long) {
        val environment = state.value.environments.find { it.id == id } ?: return
        if (environment.distribution == Distribution.Termux) {
            if (environment.status in setOf(EnvironmentStatus.Stopped, EnvironmentStatus.Failed, EnvironmentStatus.Ready)) {
                termux.install()
            }
            return
        }
        // A catalog environment without its rootfs on disk is still installing: Start and
        // Retry both mean "make sure the install runs", which resumes it where it stopped.
        if (environment.rootfs != null && !rootfsInstaller.installed(environment)) {
            rootfsInstaller.install(environment)
            return
        }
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
        if (state.value.environments.find { it.id == id }?.status == EnvironmentStatus.Failed) {
            update(id) { it.copy(status = EnvironmentStatus.Stopped, failure = null) }
        }
    }

    override fun stop(id: Long) {
        val current = state.value
        state.value = current.copy(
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

    override fun openSession(id: Long): Long? {
        val existing = state.value.terminalsOf(id).firstOrNull() ?: return newSession(id)
        touchSession(existing.id)
        return existing.id
    }

    override fun newSession(id: Long): Long? {
        val current = state.value
        val environment = current.environments.find { it.id == id } ?: return null
        if (environment.status !in setOf(EnvironmentStatus.Running, EnvironmentStatus.Ready)) return null
        val now = System.currentTimeMillis()
        val number = (current.terminals.filter { it.environmentId == id }.maxOfOrNull { it.number } ?: 0) + 1
        val session = TerminalSession(nextSessionId++, id, number, "~", null, now)
        state.value = current.copy(
            terminals = current.terminals + session,
            environments = current.environments.map { if (it.id == id) it.copy(lastUsedAt = now) else it },
        )
        return session.id
    }

    override fun closeSession(sessionId: Long) {
        val current = state.value
        state.value = current.copy(terminals = current.terminals.filterNot { it.id == sessionId })
    }

    override fun touchSession(sessionId: Long) {
        val current = state.value
        val session = current.terminals.find { it.id == sessionId } ?: return
        val now = System.currentTimeMillis()
        state.value = current.copy(
            terminals = current.terminals.map { if (it.id == sessionId) it.copy(lastActiveAt = now) else it },
            environments = current.environments.map {
                if (it.id == session.environmentId) it.copy(lastUsedAt = now) else it
            },
        )
    }

    override fun createEnvironment(
        distribution: Distribution,
        name: String,
        runtime: RuntimeKind,
        declaredRuntimes: Set<RuntimeKind>?,
        profileId: String?,
        rootfs: RootfsSource?,
    ): Long {
        val name = name.plainText()
        val current = state.value
        val environment = createMockEnvironment(nextId++, distribution)
            .copy(
                customName = name.trim().ifBlank { null },
                runtime = runtime,
                declaredRuntimes = declaredRuntimes,
                profileId = profileId,
                rootfs = rootfs,
            )
        val environments = current.environments + environment
        state.value = current.copy(environments = environments)
        persistEnvironments(environments)
        // A catalog package's install starts with its environment; example packages pass null.
        if (rootfs != null) rootfsInstaller.install(environment)
        return environment.id
    }

    override fun enableTermux(): Long {
        val current = state.value
        termuxEnabled = true
        preferences.edit { putBoolean("termux_enabled", true) }
        if (current.environments.none { it.id == 3L }) {
            state.value = current.copy(environments = current.environments + termuxEnvironment())
        } else {
            update(3L) { withTermuxInstallState(it) }
        }
        termux.install()
        return 3L
    }

    override fun resetExamples(showExamples: Boolean) {
        generation++
        val current = state.value
        state.value = current.copy(
            environments = visibleBuiltIns(showExamples) +
                current.environments.filter { it.isUserCreated },
            terminals = if (showExamples) {
                exampleTerminals + current.terminals.filter { it.environmentId >= FIRST_USER_ENVIRONMENT_ID }
            } else {
                current.terminals.filter {
                    it.environmentId >= FIRST_USER_ENVIRONMENT_ID || (it.environmentId == 3L && termuxEnabled)
                }
            },
            showExamples = showExamples,
        )
        preferences.edit { putBoolean("examples", showExamples) }
    }

    override fun rename(id: Long, name: String) {
        val normalized = name.plainText().trim()
        if (normalized.isEmpty()) return
        val current = state.value
        val environment = current.environments.find { it.id == id && it.canRename } ?: return
        val updated = current.environments.map { if (it.id == id) it.copy(customName = normalized) else it }
        if (environment.isUserCreated) persistEnvironments(updated)
        else preferences.edit { putString("example_name_$id", normalized) }
        state.value = current.copy(environments = updated)
    }

    override fun setRuntime(id: Long, runtime: RuntimeKind) {
        val current = state.value
        val environment = current.environments.find { it.id == id } ?: return
        if (!runtime.rootfs || !environment.runtime.rootfs || environment.runtime == runtime) return
        if (environment.status != EnvironmentStatus.Stopped && environment.status != EnvironmentStatus.Failed) return
        // A profile belongs to one runtime, so a new runtime starts from its default profile.
        val updated = current.environments.map { if (it.id == id) it.copy(runtime = runtime, profileId = null) else it }
        if (environment.isUserCreated) persistEnvironments(updated)
        else preferences.edit {
            putString("example_runtime_$id", runtime.name)
            putString("example_profile_$id", "")
        }
        state.value = current.copy(environments = updated)
    }

    override fun setProfile(id: Long, profileId: String?) {
        val current = state.value
        val environment = current.environments.find { it.id == id } ?: return
        val updated = current.environments.map { if (it.id == id) it.copy(profileId = profileId) else it }
        if (environment.isUserCreated) persistEnvironments(updated)
        else preferences.edit { putString("example_profile_$id", profileId.orEmpty()) }
        state.value = current.copy(environments = updated)
    }

    override fun forgetProfile(profileId: String) {
        state.value.environments.filter { it.profileId == profileId }.forEach { setProfile(it.id, null) }
    }

    override fun delete(id: Long): Boolean = deleteAll(setOf(id))

    override fun deleteAll(ids: Set<Long>): Boolean {
        val current = state.value
        val eligible = current.environments.filter { it.id in ids && it.canDelete }
        if (ids.isEmpty() || eligible.size != ids.size) return false
        val remaining = current.environments.filterNot { it.id in ids }
        persistEnvironments(remaining)
        state.value = current.copy(
            environments = remaining,
            terminals = current.terminals.filterNot { it.environmentId in ids },
        )
        // A deleted environment's files — rootfs, home, partial downloads — go with it.
        ids.forEach { id -> File(filesDir, "environments/$id").deleteRecursively() }
        return true
    }

    private fun setStatus(id: Long, status: EnvironmentStatus) = update(id) { it.copy(status = status) }

    private fun update(id: Long, change: (LinuxEnvironment) -> LinuxEnvironment) {
        val current = state.value
        state.value = current.copy(environments = current.environments.map { if (it.id == id) change(it) else it })
    }

    private fun createMockEnvironment(id: Long, distribution: Distribution) = LinuxEnvironment(
        id = id,
        distribution = distribution,
        runtime = RuntimeKind.PRoot,
        storage = "0 MB",
        status = EnvironmentStatus.Stopped,
    )

    private fun demoEnvironments() = initial.map { env ->
        // With examples on, id 3 doubles as the real Termux environment once it is enabled.
        withTermuxInstallState(
            env.copy(
                customName = preferences.getString("example_name_${env.id}", null) ?: env.customName,
                runtime = savedRuntime(preferences.getString("example_runtime_${env.id}", null)) ?: env.runtime,
                // An empty saved value means the default profile was chosen; no saved value keeps the example's own.
                profileId = preferences.getString("example_profile_${env.id}", null)
                    .let { saved -> if (saved == null) env.profileId else saved.ifEmpty { null } },
            ),
        )
    }

    private fun visibleBuiltIns(showExamples: Boolean): List<LinuxEnvironment> = when {
        showExamples -> demoEnvironments()
        termuxEnabled -> listOf(termuxEnvironment())
        else -> emptyList()
    }

    /** The real Termux environment's row: its status follows the install, not a mock timer. */
    private fun termuxEnvironment(): LinuxEnvironment = withTermuxInstallState(initial.last())

    private fun withTermuxInstallState(env: LinuxEnvironment): LinuxEnvironment {
        if (env.distribution != Distribution.Termux || !termuxEnabled) return env
        return when (val install = termux.state.value) {
            TermuxInstaller.State.Installed -> env.copy(status = EnvironmentStatus.Ready, failure = null)
            is TermuxInstaller.State.Failed -> env.copy(
                status = EnvironmentStatus.Failed,
                failure = install.reason,
            )
            is TermuxInstaller.State.Installing -> env.copy(status = EnvironmentStatus.Starting, failure = null)
            TermuxInstaller.State.Idle ->
                if (termux.installed()) env.copy(status = EnvironmentStatus.Ready, failure = null) else env
        }
    }

    private fun applyTermuxInstall(install: TermuxInstaller.State) {
        update(3L) { withTermuxInstallState(it) }
    }

    /** The install state drives a rootfs environment's card status, like the Termux one. */
    private fun withRootfsInstallState(env: LinuxEnvironment): LinuxEnvironment {
        if (env.rootfs == null) return env
        return when (val install = rootfsInstaller.stateOf(env.id)) {
            RootfsInstall.Installed -> env.copy(status = EnvironmentStatus.Ready, failure = null)
            is RootfsInstall.Failed -> env.copy(status = EnvironmentStatus.Failed, failure = install.reason)
            is RootfsInstall.Installing -> env.copy(status = EnvironmentStatus.Starting, failure = null)
            RootfsInstall.Idle ->
                if (rootfsInstaller.installed(env)) {
                    env.copy(status = EnvironmentStatus.Ready, failure = null)
                } else {
                    env.copy(status = EnvironmentStatus.Stopped, failure = null)
                }
        }
    }

    private fun applyRootfsInstalls() {
        val current = state.value
        val updated = current.environments.map { env ->
            if (env.rootfs != null) withRootfsInstallState(env) else env
        }
        if (updated != current.environments) {
            state.value = current.copy(environments = updated)
        }
    }

    private fun readSavedEnvironments(): List<LinuxEnvironment> {
        val saved = preferences.getString("environments", null)
        if (saved == null) {
            return preferences.getString("created", "").orEmpty().split(",")
                .mapNotNull { value -> Distribution.entries.firstOrNull { it.name == value } }
                .mapIndexed { index, distribution -> createMockEnvironment(FIRST_USER_ENVIRONMENT_ID + index, distribution) }
        }
        val records = runCatching { JSONArray(saved) }.getOrNull() ?: return emptyList()
        return (0 until records.length()).mapNotNull { index ->
            val record = records.optJSONObject(index) ?: return@mapNotNull null
            val id = record.optLong("id")
            val distribution = Distribution.entries.firstOrNull { it.name == record.optString("distribution") }
                ?: return@mapNotNull null
            if (id < FIRST_USER_ENVIRONMENT_ID) return@mapNotNull null
            val environment = createMockEnvironment(id, distribution)
            environment.copy(
                customName = record.optString("name").ifBlank { null },
                runtime = savedRuntime(record.optString("runtime")) ?: environment.runtime,
                declaredRuntimes = record.optJSONArray("declaredRuntimes")?.let { list ->
                    (0 until list.length()).mapNotNull { savedRuntime(list.optString(it)) }.toSet()
                },
                profileId = record.optString("profileId").takeUnless { record.isNull("profileId") || it.isBlank() },
                rootfs = readRootfs(record),
            )
        }
    }

    /** The catalog entry an environment downloads; records without a valid one keep none. */
    private fun readRootfs(record: JSONObject): RootfsSource? {
        val value = record.optJSONObject("rootfs") ?: return null
        val url = value.optString("url")
        val sha256 = value.optString("sha256")
        if (url.isBlank() || sha256.isBlank()) return null
        val chunks = value.optJSONArray("chunkSha256")
        return RootfsSource(
            itemId = value.optString("itemId"),
            url = url,
            sha256 = sha256,
            size = value.optLong("size"),
            chunkSize = if (value.isNull("chunkSize")) null else value.optLong("chunkSize"),
            chunkSha256 = chunks?.let { list -> (0 until list.length()).map { list.optString(it) } }
                ?: emptyList(),
            format = value.optString("format"),
            compression = value.optString("compression"),
            distribution = value.optString("distribution"),
            release = value.optString("release"),
            installedSize = value.optLong("installedSize"),
        )
    }

    private fun rootfsJson(source: RootfsSource): JSONObject = JSONObject()
        .put("itemId", source.itemId)
        .put("url", source.url)
        .put("sha256", source.sha256)
        .put("size", source.size)
        .put("chunkSize", source.chunkSize ?: JSONObject.NULL)
        .put("chunkSha256", JSONArray(source.chunkSha256))
        .put("format", source.format)
        .put("compression", source.compression)
        .put("distribution", source.distribution)
        .put("release", source.release)
        .put("installedSize", source.installedSize)

    private fun persistEnvironments(environments: List<LinuxEnvironment>) {
        val records = JSONArray()
        environments.filter { it.isUserCreated }.forEach { env ->
            records.put(
                JSONObject()
                    .put("id", env.id)
                    .put("distribution", env.distribution.name)
                    .put("name", env.customName.orEmpty())
                    .put("runtime", env.runtime.name)
                    .put("declaredRuntimes", env.declaredRuntimes?.let { set -> JSONArray(set.map { it.name }) })
                    .put("profileId", env.profileId ?: JSONObject.NULL)
                    .put("rootfs", env.rootfs?.let(::rootfsJson) ?: JSONObject.NULL),
            )
        }
        preferences.edit {
            putString("environments", records.toString())
            putLong("next_environment_id", nextId)
            remove("created")
        }
    }
}

/** Only rootfs runtimes are stored; anything else leaves the environment's own runtime in place. */
private fun savedRuntime(name: String?): RuntimeKind? = RuntimeKind.entries.firstOrNull { it.name == name && it.rootfs }
