package dev.zerotermux.terminal.data

import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.OsReleaseInfo
import dev.zerotermux.environment.RuntimeProfile
import dev.zerotermux.environment.SessionStart
import dev.zerotermux.plugins.data.PluginSessionStreams
import dev.zerotermux.plugins.data.RegionImplementationException
import dev.zerotermux.plugins.region.RegionCallOrigin
import dev.zerotermux.plugins.region.SessionStreamDirection
import dev.zerotermux.plugins.region.StreamBudgets
import dev.zerotermux.plugins.region.StreamRewrite
import dev.zerotermux.plugins.scriptRunsAsRoot
import dev.zerotermux.plugins.scriptWireName
import dev.zerotermux.terminal.SessionStreamLinks
import java.util.concurrent.atomic.AtomicLong
import org.json.JSONArray
import org.json.JSONObject

/** The `session.open@1` arguments and results as the contract encodes them, and back. */
internal object SessionOpenArgs {

    fun encode(environment: LinuxEnvironment, profile: RuntimeProfile?, start: SessionStart, title: String?): JSONObject {
        val os = environment.osRelease ?: OsReleaseInfo.EMPTY
        return JSONObject()
            .put(
                "environment",
                JSONObject()
                    .put("id", environment.id)
                    .put("name", environment.customName ?: environment.distribution.name)
                    .put(
                        "os",
                        JSONObject().put("id", os.id).put("idLike", JSONArray(os.idLike))
                            .put("versionId", os.versionId ?: JSONObject.NULL),
                    )
                    .put("runtime", environment.runtime.scriptWireName)
                    .put("root", scriptRunsAsRoot(environment.runtime, profile)),
            )
            .put("command", JSONArray(start.command))
            .put("workingDirectory", start.workingDirectory ?: JSONObject.NULL)
            .put("variables", JSONObject(start.variables))
            .put("title", title ?: JSONObject.NULL)
    }

    /** The contract's session record. */
    fun session(id: Long, environmentId: Long, title: String?): JSONObject =
        JSONObject().put("id", id).put("environmentId", environmentId).put("title", title ?: JSONObject.NULL)

    /**
     * The start the links settled on. The contract check already passed; what it cannot
     * express (an absolute working directory, names a process environment can carry) is
     * checked here, and a start the host cannot launch fails the open.
     */
    fun start(args: JSONObject, defaults: SessionStart): SessionStart {
        val command = args.optJSONArray("command")?.let { list -> (0 until list.length()).map { list.getString(it) } }
            ?: defaults.command
        val variables = args.optJSONObject("variables")?.let { map -> map.keys().asSequence().associateWith { map.getString(it) } }
            ?: defaults.variables
        val start = SessionStart(command, args.optText("workingDirectory"), variables)
        start.problem()?.let { throw RegionImplementationException("the session cannot start: $it") }
        return start
    }

    /** The start a replacement's [result] supplies: its command, with the arguments it was given otherwise. */
    fun replacement(result: JSONObject, args: JSONObject, defaults: SessionStart): SessionStart {
        val supplied = result.optJSONArray("command")
            ?: throw RegionImplementationException("the replacement supplied no command")
        return start(JSONObject(args.toString()).put("command", supplied), defaults)
    }

    fun title(args: JSONObject): String? = args.optText("title")

    private fun JSONObject.optText(name: String): String? = if (isNull(name)) null else optString(name)
}

/**
 * One live local session's stream links: [PluginSessionStreams] seen from the terminal,
 * with the session's own record and chunk counters.
 */
internal class LocalStreamLinks(
    private val streams: PluginSessionStreams,
    private val environment: LinuxEnvironment,
    private val sessionId: Long,
    private val title: () -> String?,
) : SessionStreamLinks {
    private val inputSeq = AtomicLong()
    private val outputSeq = AtomicLong()

    override val budgets: StreamBudgets get() = streams.budgets

    override fun linked(direction: SessionStreamDirection): Boolean = streams.linked(direction, environment.id, sessionId)

    override suspend fun rewrite(direction: SessionStreamDirection, bytes: ByteArray, origin: RegionCallOrigin): StreamRewrite {
        val seq = (if (direction == SessionStreamDirection.Input) inputSeq else outputSeq).getAndIncrement()
        return streams.rewrite(direction, environment.id, SessionOpenArgs.session(sessionId, environment.id, title()), origin, seq, bytes)
    }

    override fun fellBehind(direction: SessionStreamDirection) = streams.fellBehind(direction, environment.id, sessionId)
}
