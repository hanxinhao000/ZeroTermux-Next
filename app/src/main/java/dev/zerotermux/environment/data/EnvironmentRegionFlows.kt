package dev.zerotermux.environment.data

import dev.zerotermux.environment.DirectoryBind
import dev.zerotermux.environment.Distribution
import dev.zerotermux.environment.EnvironmentCreation
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.OsReleaseInfo
import dev.zerotermux.environment.PluginRuntimeRef
import dev.zerotermux.environment.RootfsSource
import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.environment.RuntimeProfile
import dev.zerotermux.plugins.data.PluginRegionChains
import dev.zerotermux.plugins.data.RegionArgRule
import dev.zerotermux.plugins.data.RegionCall
import dev.zerotermux.plugins.data.RegionCallResult
import dev.zerotermux.plugins.region.RegionCallOrigin
import dev.zerotermux.plugins.region.RegionContracts
import dev.zerotermux.plugins.region.RegionId
import dev.zerotermux.plugins.scriptRunsAsRoot
import dev.zerotermux.plugins.scriptWireName
import java.io.File
import org.json.JSONArray
import org.json.JSONObject

/** What the person asked a new environment to be, as the create form hands it over. */
internal data class EnvironmentCreateRequest(
    val distribution: Distribution,
    val name: String,
    val runtime: RuntimeKind,
    val declaredRuntimes: Set<RuntimeKind>?,
    val profileId: String?,
    val rootfs: RootfsSource?,
    val pluginRuntime: PluginRuntimeRef?,
)

/** How an `environment.start` call came out. */
internal sealed interface EnvironmentStartOutcome {
    /** The call went through; [started] is the host's (or a replacing plugin's) own answer. */
    data class Finished(val started: Boolean) : EnvironmentStartOutcome

    data class Blocked(val pluginId: String, val pluginName: String, val reason: String?) : EnvironmentStartOutcome
}

/**
 * The three environment regions (`environment.create@1`, `environment.start@1`,
 * `environment.stop@1`) as the backend's flows use them: arguments encoded as the contracts
 * describe them, the host's work run with the arguments the links settled on, and a plugin's
 * cancellation handed back as data. Kept apart from the backend so the flows can be tested
 * with any chain.
 */
internal class EnvironmentRegionFlows(
    private val chains: PluginRegionChains,
    /** The name the person sees for a plugin id. */
    private val pluginName: (String) -> String,
    /** The record a created environment holds, for the call's result. */
    private val environmentOf: (Long) -> LinuxEnvironment,
    private val profileFor: (LinuxEnvironment) -> RuntimeProfile?,
    private val directories: OwnPluginDirectories,
) {
    /**
     * Runs a creation through the chain. [prospective] is the record the environment will
     * get (its id not yet taken); [work] creates the record from the settled request and
     * returns its id. A cancelling plugin leaves nothing created.
     */
    suspend fun create(
        origin: RegionCallOrigin,
        prospective: LinuxEnvironment,
        request: EnvironmentCreateRequest,
        work: suspend (EnvironmentCreateRequest) -> Long,
    ): EnvironmentCreation {
        // A full data package is being written or restored; the answer names the reason instead of failing inside the backend.
        if (ExportGate.exclusive) {
            return EnvironmentCreation.Blocked("", "", "All data is being exported or imported. Try again when it has finished.")
        }
        val args = JSONObject()
            .put("name", request.name)
            .put("distribution", distributionWord(request.distribution))
            .put("runtime", request.runtime.scriptWireName)
        request.pluginRuntime?.let {
            args.put("pluginRuntime", JSONObject().put("plugin", it.pluginId).put("runtime", it.runtimeId))
        }
        request.profileId?.let { args.put("profile", it) }
        val call = RegionCall(RegionContracts.EnvironmentCreate.id, prospective, origin, args)
        val result = chains.call(call) { settled ->
            val id = work(
                request.copy(
                    name = settled.getString("name"),
                    profileId = if (settled.has("profile")) settled.getString("profile") else null,
                ),
            )
            val created = environmentOf(id)
            JSONObject().put("environment", environmentJson(created, profileFor(created)))
        }
        return when (result) {
            is RegionCallResult.Completed -> EnvironmentCreation.Created(
                result.result.getJSONObject("environment").getLong("id"),
            )
            is RegionCallResult.Cancelled ->
                EnvironmentCreation.Blocked(result.by, pluginName(result.by), result.reason)
        }
    }

    /**
     * Runs a start through the chain. [work] brings the environment up with the variables and
     * binds the links added and says whether it came up; a cancelling plugin stops it before
     * [work] runs.
     */
    suspend fun start(
        origin: RegionCallOrigin,
        environment: LinuxEnvironment,
        work: suspend (SessionAdditions.Added) -> Boolean,
    ): EnvironmentStartOutcome {
        val args = JSONObject()
            .put("environment", environmentJson(environment, profileFor(environment)))
            .put("variables", JSONObject())
            .put("binds", JSONArray())
        val call = RegionCall(RegionContracts.EnvironmentStart.id, environment, origin, args)
        val result = chains.call(call) { settled ->
            JSONObject().put("started", work(additions(settled)))
        }
        return when (result) {
            is RegionCallResult.Completed -> EnvironmentStartOutcome.Finished(result.result.optBoolean("started"))
            is RegionCallResult.Cancelled ->
                EnvironmentStartOutcome.Blocked(result.by, pluginName(result.by), result.reason)
        }
    }

    /**
     * Runs a stop through the chain; links only observe, and a runtime plugin may carry out
     * the stop of its own environments. Returns whether a plugin did, in which case [work]
     * did not run.
     */
    suspend fun stop(origin: RegionCallOrigin, environment: LinuxEnvironment, work: suspend () -> Unit): Boolean {
        val args = JSONObject().put("environment", environmentJson(environment, profileFor(environment)))
        val call = RegionCall(RegionContracts.EnvironmentStop.id, environment, origin, args)
        val result = chains.call(call) {
            work()
            JSONObject()
        }
        return (result as? RegionCallResult.Completed)?.replacedBy != null
    }

    /** The settled start arguments as host paths; the rule already refused anything else. */
    private fun additions(settled: JSONObject): SessionAdditions.Added {
        val variables = settled.getJSONObject("variables")
        val binds = settled.getJSONArray("binds")
        return SessionAdditions.Added(
            variables = variables.keys().asSequence().associateWith { variables.getString(it) },
            binds = (0 until binds.length()).map { index ->
                val bind = binds.getJSONObject(index)
                DirectoryBind(
                    host = checkNotNull(directories.hostPath(bind.getString("source"))) { "bind source passed its rule" }.path,
                    guest = bind.getString("target"),
                )
            },
        )
    }
}

/**
 * The host rules plugin-changed arguments must keep beyond the contracts' types and access:
 * a changed configuration profile is one the create form offers, and a start link adds only
 * variables and binds that the host would let a plugin add.
 */
internal class EnvironmentRegionRules(
    private val directories: OwnPluginDirectories,
    /** Whether a profile with this id exists for the runtime. */
    private val profileKnown: (RuntimeKind, String) -> Boolean,
) {
    fun all(): Map<RegionId, RegionArgRule> = mapOf(
        RegionContracts.EnvironmentCreate.id to ::createRule,
        RegionContracts.EnvironmentStart.id to ::startRule,
    )

    private fun createRule(pluginId: String, before: JSONObject, after: JSONObject): String? {
        if (!after.has("profile")) return null
        val runtime = runtimeOf(after.getString("runtime")) ?: return "unknown runtime"
        return if (profileKnown(runtime, after.getString("profile"))) null else "profile ${after.getString("profile")} does not exist"
    }

    private fun startRule(pluginId: String, before: JSONObject, after: JSONObject): String? {
        val oldVariables = before.getJSONObject("variables")
        val variables = after.getJSONObject("variables")
        for (key in variables.keys()) {
            if (key in oldVariables.keys().asSequence().toSet()) continue
            if (!VARIABLE_NAME.matches(key) || key == "HOME" || key == "SHELL" || key.startsWith("ZT_")) {
                return "variable $key is not allowed"
            }
            if ('\u0000' in variables.getString(key)) return "variable $key holds a NUL"
        }
        val oldBinds = before.getJSONArray("binds").length()
        val binds = after.getJSONArray("binds")
        for (index in oldBinds until binds.length()) {
            val bind = binds.getJSONObject(index)
            val source = bind.getString("source")
            if (directories.hostPath(source, pluginId) == null) return "bind source $source is not the plugin's own directory"
            val target = bind.getString("target")
            if (!target.startsWith("/") || target == "/" || target.split('/').any { it == ".." || it == "." }) {
                return "bind target $target is not an absolute guest path"
            }
        }
        return null
    }

    private companion object {
        val VARIABLE_NAME = Regex("[A-Za-z_][A-Za-z0-9_]*")
    }
}

/**
 * The directories a plugin owns, as it sees them inside an environment
 * (`/opt/zerotermux/plugins/<id>` for its package, `/var/lib/zerotermux/plugins/<id>` for
 * its data) mapped to the host directories bound there.
 */
internal class OwnPluginDirectories(
    private val pluginsRoot: File,
    private val dataRoot: File,
    /** The installed version of a plugin, null when it is not installed. */
    private val versionOf: (String) -> String?,
) {
    /**
     * The host directory behind [guestPath], or null when it is not a directory inside a
     * plugin's own package or data directory; with [only], that plugin's. Symlinks that
     * lead out of the directory do not count.
     */
    fun hostPath(guestPath: String, only: String? = null): File? {
        val (base, rest) = split(guestPath) ?: return null
        val (pluginId, root) = base
        if (only != null && only != pluginId) return null
        val segments = rest.removePrefix("/").takeIf { rest.isNotEmpty() }?.split('/').orEmpty()
        if (rest.isNotEmpty() && (!rest.startsWith("/") || segments.any { it.isEmpty() || it == "." || it == ".." })) return null
        val rootDir = root(pluginId) ?: return null
        val file = segments.fold(rootDir) { dir, segment -> File(dir, segment) }
        val canonical = file.canonicalFile
        return file.takeIf { canonical.isDirectory && canonical.path.startsWith(rootDir.canonicalFile.path) }
    }

    private fun split(path: String): Pair<Pair<String, (String) -> File?>, String>? {
        for ((prefix, root) in listOf<Pair<String, (String) -> File?>>(
            PACKAGE_PREFIX to { id -> versionOf(id)?.let { File(File(pluginsRoot, id), it) } },
            DATA_PREFIX to { id -> File(dataRoot, id) },
        )) {
            if (!path.startsWith("$prefix/")) continue
            val tail = path.removePrefix("$prefix/")
            val id = tail.substringBefore('/')
            if (id.isEmpty() || id == "." || id == "..") return null
            return (id to root) to tail.removePrefix(id)
        }
        return null
    }

    private companion object {
        const val PACKAGE_PREFIX = "/opt/zerotermux/plugins"
        const val DATA_PREFIX = "/var/lib/zerotermux/plugins"
    }
}

/** The environment as `environment.*` regions describe it. */
internal fun environmentJson(environment: LinuxEnvironment, profile: RuntimeProfile?): JSONObject {
    val os = environment.osRelease ?: OsReleaseInfo.EMPTY
    return JSONObject()
        .put("id", environment.id)
        .put("name", environment.customName ?: environment.distribution.name)
        .put(
            "os",
            JSONObject().put("id", os.id).put("idLike", JSONArray(os.idLike)).put("versionId", os.versionId ?: JSONObject.NULL),
        )
        .put("runtime", environment.runtime.scriptWireName)
        .put("root", scriptRunsAsRoot(environment.runtime, profile))
}

private fun distributionWord(distribution: Distribution): String = distribution.name.lowercase()

private fun runtimeOf(word: String): RuntimeKind? = RuntimeKind.entries.firstOrNull { it.scriptWireName == word }
