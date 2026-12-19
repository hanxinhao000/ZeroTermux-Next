package dev.zerotermux.plugins.data.program

import dev.zerotermux.plugins.ProgramKey
import dev.zerotermux.plugins.data.rpc.RpcCodes
import dev.zerotermux.plugins.data.rpc.RpcError
import dev.zerotermux.plugins.data.rpc.RpcReply
import dev.zerotermux.plugins.region.RegionBehavior
import dev.zerotermux.plugins.region.RegionCatalog
import dev.zerotermux.plugins.region.RegionCategory
import dev.zerotermux.plugins.region.RegionContracts
import dev.zerotermux.plugins.region.RegionId
import dev.zerotermux.plugins.region.RegionProblem
import dev.zerotermux.plugins.region.resultProblems
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import org.json.JSONObject

/** Where one pushed value sits: one plugin's part of a region, for an environment or one session of it. */
internal data class SurfaceKey(
    val pluginId: String,
    val environmentId: Long,
    val region: RegionId,
    /** The session the value is for; null means every session of the environment. */
    val session: Long?,
)

/** The ids of a plugin's own contributions that pushed items may point at. */
internal data class SurfaceReferences(
    /** Page and panel ids, which `opens` may name. */
    val pages: Set<String>,
    /** Action ids, which `action` and `target` may name besides the pages. */
    val actions: Set<String>,
)

/**
 * The data programs push into interface regions with `surface/update` (protocol 3 spec 4.3).
 * A push is checked against the region's contract and the plugin's manifest before it is kept,
 * so drawing never waits on a plugin and never meets a malformed value: a bad push leaves the
 * plugin's previous value as it was. The values live as long as the app process unless the
 * plugin, the environment or the session they belong to goes away.
 */
internal class ProgramSurfaces(
    /** The behaviors [pluginId] declared for the region, or null when it declared none. */
    private val declared: (pluginId: String, region: RegionId) -> Set<RegionBehavior>?,
    private val references: (pluginId: String) -> SurfaceReferences,
    /** The environment [sessionId] belongs to, or null when no such session is open. */
    private val sessionEnvironment: (sessionId: Long) -> Long?,
    private val catalog: RegionCatalog = RegionContracts.catalog,
) {
    private val state = MutableStateFlow<Map<SurfaceKey, JSONObject>>(emptyMap())

    /** Every kept value. */
    val values: StateFlow<Map<SurfaceKey, JSONObject>> = state.asStateFlow()

    /** `surface/update` from the program of [key]. */
    fun update(key: ProgramKey, params: JSONObject): RpcReply {
        params.keys().asSequence().firstOrNull { it !in PARAMS }?.let { return invalid(RegionProblem(it, "unknown-field")) }
        val region = (params.opt("region") as? String)?.let(RegionId::parse)
            ?: return invalid(RegionProblem("region", "missing-or-malformed"))
        val contract = catalog.find(region)
        val may = declared(key.pluginId, region)
        if (contract == null || contract.category != RegionCategory.Surface || may == null || RegionBehavior.ModifyResult !in may) {
            return RpcReply.Err(RpcError(NOT_DECLARED, "region not declared", JSONObject().put("region", region.toString())))
        }
        val session = when (val scope = params.opt("scope")) {
            null, JSONObject.NULL -> null
            is JSONObject -> {
                scope.keys().asSequence().firstOrNull { it != "session" }?.let { return invalid(RegionProblem("scope.$it", "unknown-field")) }
                val id = (scope.opt("session") as? Number)?.takeIf { it.toDouble() == it.toLong().toDouble() }?.toLong()
                    ?: return invalid(RegionProblem("scope.session", "missing-or-malformed"))
                if (contract.args.none { it.name == "session" }) return invalid(RegionProblem("scope.session", "region-has-no-sessions"))
                if (sessionEnvironment(id) != key.environmentId) return RpcReply.Err(RpcError(NOT_FOUND, "unknown session"))
                id
            }
            else -> return invalid(RegionProblem("scope", "wrong-type"))
        }
        val value = params.opt("value") as? JSONObject ?: return invalid(RegionProblem("value", "wrong-type"))
        val limit = if (region.name == "terminal.layout") LAYOUT_BYTES else VALUE_BYTES
        if (value.toString().toByteArray().size > limit) return RpcReply.Err(RpcError(TOO_LARGE, "value too large"))
        val at = SurfaceKey(key.pluginId, key.environmentId, region, session)
        // An empty value takes the plugin's part back.
        if (value.length() == 0) {
            state.update { it - at }
            return RpcReply.Ok(JSONObject())
        }
        val problems = buildList {
            // Fields may be left out of a push: a missing list is an empty one.
            val omittable = contract.result.mapTo(HashSet()) { "result.${it.name}" }
            addAll(contract.resultProblems(null, value).filterNot { it.problem == "missing" && it.path in omittable })
            for (field in contract.result) {
                val items = value.opt(field.name) as? JSONArray ?: continue
                if (items.length() > MAX_ITEMS) add(RegionProblem("result.${field.name}", "too-many-items"))
            }
            checkItems(value, "result", references(key.pluginId), this)
        }
        if (problems.isNotEmpty()) return invalid(problems)
        state.update { it + (at to value) }
        return RpcReply.Ok(JSONObject())
    }

    /** The plugin was disabled, updated, uninstalled or paused: what it pushed goes. */
    fun clearPlugin(pluginId: String) = state.update { all -> all.filterKeys { it.pluginId != pluginId } }

    fun clearInstance(key: ProgramKey) =
        state.update { all -> all.filterKeys { it.pluginId != key.pluginId || it.environmentId != key.environmentId } }

    fun clearAll() = state.update { emptyMap() }

    fun clearEnvironment(environmentId: Long) = state.update { all -> all.filterKeys { it.environmentId != environmentId } }

    fun clearSession(sessionId: Long) = state.update { all -> all.filterKeys { it.session != sessionId } }

    /** Pushed items run nothing themselves and point only at the plugin's own contributions. */
    private fun checkItems(node: Any?, path: String, known: SurfaceReferences, out: MutableList<RegionProblem>) {
        when (node) {
            is JSONObject -> node.keys().forEach { name ->
                val child = node.get(name)
                val here = "$path.$name"
                when {
                    name == "run" -> out += RegionProblem(here, "not-allowed")
                    name == "opens" && child is String && child !in known.pages -> out += RegionProblem(here, "unknown-contribution")
                    (name == "action" || name == "target") && child is String &&
                        child !in known.pages && child !in known.actions -> out += RegionProblem(here, "unknown-contribution")
                    else -> checkItems(child, here, known, out)
                }
            }
            is JSONArray -> for (i in 0 until node.length()) checkItems(node.get(i), "$path.$i", known, out)
        }
    }

    private fun invalid(problem: RegionProblem) = invalid(listOf(problem))

    private fun invalid(problems: List<RegionProblem>) = RpcReply.Err(
        RpcError(
            RpcCodes.INVALID_PARAMS, "invalid params",
            JSONObject().put("problems", JSONArray(problems.map { it.toJson() })),
        ),
    )

    private companion object {
        val PARAMS = setOf("region", "scope", "value")
        const val NOT_DECLARED = -32002
        const val NOT_FOUND = -32004
        const val TOO_LARGE = -32007
        const val VALUE_BYTES = 64 * 1024
        const val LAYOUT_BYTES = 256 * 1024
        const val MAX_ITEMS = 32
    }
}
