package dev.zerotermux.plugins.data

import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.plugins.InstalledPlugin
import dev.zerotermux.plugins.PluginSessionContext
import dev.zerotermux.plugins.data.rpc.RpcResult
import dev.zerotermux.plugins.region.RegionCallOrigin
import dev.zerotermux.plugins.region.RegionId
import dev.zerotermux.plugins.runs.HookSkipReason
import org.json.JSONObject

/** One call of a blocking region, as its flow hands it to [PluginRegionChains.call]. */
internal data class RegionCall(
    val region: RegionId,
    val environment: LinuxEnvironment,
    val origin: RegionCallOrigin,
    /** The arguments, encoded as the region's contract describes them. */
    val args: JSONObject,
    /** The session the call concerns, which narrows links registered for some sessions. */
    val sessionId: Long? = null,
    /** What translated schema 2 hooks are told about the session; null when none is concerned. */
    val session: PluginSessionContext? = null,
)

/** How a blocking call came out. Every outcome names the trace it wrote. */
internal sealed interface RegionCallResult {
    val invocation: String

    /**
     * The call produced [result] with the arguments [args] the host's implementation ran
     * with. [replacedBy] names the schema 3 replacer that produced it instead of the host;
     * [changedBy] the plugins whose links changed the arguments or the result, outermost first.
     */
    data class Completed(
        override val invocation: String,
        val result: JSONObject,
        val args: JSONObject,
        val replacedBy: String? = null,
        val changedBy: List<String> = emptyList(),
    ) : RegionCallResult

    /** [by]'s link stopped the call; [reason] is what the person may see, null when it gave none that fits. */
    data class Cancelled(
        override val invocation: String,
        val by: String,
        val reason: String?,
    ) : RegionCallResult
}

/**
 * The host's own implementation of a region could not do its work. Implementations throw it
 * so links may answer in its place (a modify-result link's `return`); when none does, the
 * call's caller gets it back after the trace is written.
 */
internal class RegionImplementationException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * How the chain reaches schema 3 links: a plugin's program in an environment, or one phase of
 * a one-shot script. Kept apart from program instances and script launching so the executor
 * can be exercised with any timing or failure.
 */
internal interface RegionLinkRunner {
    /**
     * Brings [pluginId]'s program in [environmentId] to running for [region], spending at
     * most [budgetMs]; null when it is ready, otherwise why the link is skipped.
     */
    suspend fun prepare(pluginId: String, environmentId: Long, region: RegionId, budgetMs: Long): HookSkipReason?

    /**
     * Sends `hook/invoke` with [params] and waits for the answer without a deadline: the
     * executor keeps the link's own time, which excludes the `hook/next` it serves, and
     * cancels the call (the program is sent `$/cancel`) when that runs out.
     */
    suspend fun invoke(pluginId: String, environmentId: Long, params: JSONObject): RpcResult

    /**
     * Runs one phase ([method] is `intercept/before` or `intercept/after`) of [plugin]'s
     * one-shot [script] in [environment] and waits for its answer; cancellation ends the
     * process. A process that ends before answering is [RpcResult.Closed].
     */
    suspend fun runScript(
        plugin: InstalledPlugin,
        environment: LinuxEnvironment,
        script: String,
        method: String,
        params: JSONObject,
    ): RpcResult

    /** Whether [runScript] can start one-shot scripts; when not, script links are skipped as unavailable. */
    val runsScripts: Boolean get() = true

    /**
     * A call in [region] is about to run in [environmentId]: starts the programs that
     * activate on it (`region:` activation) so the links they register at their handshake
     * join this very call, waiting at most [budgetMs] (protocol 3, 3.2).
     */
    suspend fun activate(region: RegionId, environmentId: Long, budgetMs: Long) {}

    /** Sends [method] as a notification to [pluginId]'s running program in [environmentId]; false when it is not running. */
    fun notify(pluginId: String, environmentId: Long, method: String, params: JSONObject): Boolean = false
}
