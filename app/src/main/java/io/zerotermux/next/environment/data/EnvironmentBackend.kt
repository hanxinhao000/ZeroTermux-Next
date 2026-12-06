package io.zerotermux.next.environment.data

import android.content.SharedPreferences
import androidx.core.content.edit
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject
import io.zerotermux.next.common.DAY
import io.zerotermux.next.common.HOUR
import io.zerotermux.next.common.MINUTE
import io.zerotermux.next.common.plainText

internal enum class RuntimeKind { Avf, PRoot, Termux }
internal enum class EnvironmentStatus { Running, Stopped, Ready, Starting, Failed }
internal enum class Distribution { Debian, Ubuntu, Alpine, Termux }

internal data class LinuxEnvironment(
    val id: Long,
    val distribution: Distribution,
    val runtime: RuntimeKind,
    val storage: String,
    val status: EnvironmentStatus,
    val customName: String? = null,
    /** Epoch millis when the environment last started; set while it runs. */
    val startedAt: Long? = null,
    /** Epoch millis of the last terminal activity in this environment. */
    val lastUsedAt: Long? = null,
) {
    val canRename: Boolean get() = distribution != Distribution.Termux
    /** Termux native is the base every other environment runs on; it can't be exported or removed. */
    val canDelete: Boolean get() = distribution != Distribution.Termux
    val isUserCreated: Boolean get() = id >= FIRST_USER_ENVIRONMENT_ID
}

private const val FIRST_USER_ENVIRONMENT_ID = 4L

internal data class TerminalSession(
    val id: Long,
    val environmentId: Long,
    val number: Int,
    val directory: String,
    val lastCommand: String?,
    val lastActiveAt: Long,
    /** A foreground program still running in the session, such as an editor or a server. */
    val runningProgram: String? = null,
)

internal data class EnvironmentSnapshot(
    val environments: List<LinuxEnvironment>,
    val terminals: List<TerminalSession> = emptyList(),
    val showExamples: Boolean = false,
) {
    /** Environment IDs that have at least one open terminal session. */
    val sessions: List<Long> get() = terminals.map { it.environmentId }.distinct()

    fun terminalsOf(environmentId: Long): List<TerminalSession> =
        terminals.filter { it.environmentId == environmentId }.sortedByDescending { it.lastActiveAt }

    /** The most recently used session; the app reopens it on launch. */
    val latest: TerminalSession? get() = terminals.maxByOrNull { it.lastActiveAt }
}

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
    fun createEnvironment(distribution: Distribution, name: String): Long
    fun enableTermux(): Long
    fun resetExamples(showExamples: Boolean)
    fun rename(id: Long, name: String)
    fun delete(id: Long): Boolean
    fun deleteAll(ids: Set<Long>): Boolean
}

internal class MockEnvironmentBackend(private val preferences: SharedPreferences) : EnvironmentBackend {
    private val loadedAt = System.currentTimeMillis()
    private val initial = listOf(
        LinuxEnvironment(
            1, Distribution.Debian, RuntimeKind.Avf, "12.4 GB", EnvironmentStatus.Running,
            startedAt = loadedAt - 42 * MINUTE, lastUsedAt = loadedAt - 6 * MINUTE,
        ),
        LinuxEnvironment(
            2, Distribution.Ubuntu, RuntimeKind.PRoot, "4.8 GB", EnvironmentStatus.Stopped,
            lastUsedAt = loadedAt - 3 * DAY,
        ),
        // Example of a failed start and of a renamed environment.
        LinuxEnvironment(
            0, Distribution.Alpine, RuntimeKind.PRoot, "96 MB", EnvironmentStatus.Failed,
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
    private var failFirstUbuntuStart = true

    override suspend fun start(id: Long) {
        val environment = state.value.environments.find { it.id == id } ?: return
        if (environment.status !in setOf(EnvironmentStatus.Stopped, EnvironmentStatus.Failed)) return
        val currentGeneration = generation
        setStatus(id, EnvironmentStatus.Starting)
        delay(1100)
        // A preview reset can restore a row with the same ID while this start is pending.
        if (id < FIRST_USER_ENVIRONMENT_ID && currentGeneration != generation) return

        val fail = id == 2L && failFirstUbuntuStart
        if (fail) failFirstUbuntuStart = false
        if (fail) {
            setStatus(id, EnvironmentStatus.Failed)
        } else {
            update(id) { it.copy(status = EnvironmentStatus.Running, startedAt = System.currentTimeMillis()) }
        }
    }

    override fun repair(id: Long) {
        if (state.value.environments.find { it.id == id }?.status == EnvironmentStatus.Failed) {
            setStatus(id, EnvironmentStatus.Stopped)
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

    override fun createEnvironment(distribution: Distribution, name: String): Long {
        val name = name.plainText()
        val current = state.value
        val environment = createMockEnvironment(nextId++, distribution).copy(customName = name.trim().ifBlank { null })
        val environments = current.environments + environment
        state.value = current.copy(environments = environments)
        persistEnvironments(environments)
        return environment.id
    }

    override fun enableTermux(): Long {
        val current = state.value
        termuxEnabled = true
        preferences.edit { putBoolean("termux_enabled", true) }
        if (current.environments.none { it.id == 3L }) {
            state.value = current.copy(environments = current.environments + initial.last())
        }
        return 3L
    }

    override fun resetExamples(showExamples: Boolean) {
        generation++
        failFirstUbuntuStart = true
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
        env.copy(customName = preferences.getString("example_name_${env.id}", null) ?: env.customName)
    }

    private fun visibleBuiltIns(showExamples: Boolean): List<LinuxEnvironment> = when {
        showExamples -> demoEnvironments()
        termuxEnabled -> listOf(initial.last())
        else -> emptyList()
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
            createMockEnvironment(id, distribution).copy(customName = record.optString("name").ifBlank { null })
        }
    }

    private fun persistEnvironments(environments: List<LinuxEnvironment>) {
        val records = JSONArray()
        environments.filter { it.isUserCreated }.forEach { env ->
            records.put(
                JSONObject()
                    .put("id", env.id)
                    .put("distribution", env.distribution.name)
                    .put("name", env.customName.orEmpty()),
            )
        }
        preferences.edit {
            putString("environments", records.toString())
            putLong("next_environment_id", nextId)
            remove("created")
        }
    }
}
