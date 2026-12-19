package dev.zerotermux.plugins.data.program

import dev.zerotermux.plugins.ProgramKey
import dev.zerotermux.plugins.ProgramRun
import dev.zerotermux.plugins.ProgramSpec
import dev.zerotermux.plugins.ProgramStartReason
import dev.zerotermux.plugins.ProgramUnavailableReason
import dev.zerotermux.plugins.data.rpc.RpcCodes
import dev.zerotermux.plugins.data.rpc.RpcError
import dev.zerotermux.plugins.data.rpc.RpcReply
import dev.zerotermux.plugins.data.rpc.RpcTransport
import dev.zerotermux.plugins.region.RegionId
import java.io.IOException
import org.json.JSONObject

/** A running program's process as the instance sees it; the real one wraps a spawned engine. */
internal interface ProgramProcess : RpcTransport {
    /**
     * Starts reading standard output into [onBytes]; [onEnded] fires once when the process
     * has exited and its output is drained, with the exit code when known.
     */
    fun start(onBytes: (ByteArray, Int, Int) -> Unit, onEnded: (Int?) -> Unit)

    /** Closes standard input, which a program treats as `exit`. */
    fun closeInput()

    /** Ends the whole process tree (SIGTERM, then SIGKILL); returns a cleanup failure, if any. */
    suspend fun terminate(): IOException?

    /** The last 64 KB of standard error so far. */
    val stderrTail: String
}

/** A started process and the `initialize` parameters to send it. */
internal class ProgramLaunch(val process: ProgramProcess, val initialize: JSONObject)

/** Builds the process for an instance; null when the environment cannot host it right now. */
internal fun interface ProgramLauncher {
    suspend fun launch(key: ProgramKey, reason: ProgramStartReason): ProgramLaunch?
}

/** What the app knows that decides whether a program may exist. */
internal interface ProgramConditions {
    /** Why [key] cannot run now (disabled, export, repair mode and so on), or null. Background is the manager's call. */
    fun blocker(key: ProgramKey): ProgramUnavailableReason?

    /** The programs of the plugins that apply to [environmentId]. */
    fun programs(environmentId: Long): List<ProgramSpec>

    fun declaresBackground(pluginId: String): Boolean

    /** [region] is declared by [pluginId] with a `script`; the program may not register for it. */
    fun isScriptRegion(pluginId: String, region: RegionId): Boolean
}

/** One answer to a subscription request. */
internal data class SubscriptionStatus(val event: String, val refusal: String?)

/**
 * The host API a running program calls (spec section 4), supplied by the API layer. Region
 * registration is handled by the instance itself because it is bound to the instance's life.
 */
internal interface ProgramApi {
    suspend fun onRequest(key: ProgramKey, method: String, params: JSONObject): RpcReply =
        RpcReply.Err(RpcError(RpcCodes.METHOD_NOT_FOUND, "unknown method: $method"))

    fun onNotification(key: ProgramKey, method: String, params: JSONObject) {}

    suspend fun subscribe(key: ProgramKey, events: List<String>): List<SubscriptionStatus> =
        events.map { SubscriptionStatus(it, "unknown-event") }

    /** The instance's process is gone: drop subscriptions and anything held for it. */
    fun instanceStopped(key: ProgramKey) {}
}

/** Receives one record per run, for the run log. */
internal fun interface ProgramRunListener {
    fun onRun(run: ProgramRun)
}

/** How a request to use an instance went. */
internal sealed interface ProgramStart {
    data object Ready : ProgramStart

    /** Not ready within the call's budget or waiting out a backoff; the caller treats it as skipped. */
    data object NotReady : ProgramStart

    data class Unavailable(val reason: ProgramUnavailableReason) : ProgramStart

    /** Paused after repeated crashes. */
    data object Paused : ProgramStart

    /** The start itself failed (handshake, launch). */
    data object Failed : ProgramStart
}
