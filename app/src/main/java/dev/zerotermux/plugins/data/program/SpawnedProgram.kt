package dev.zerotermux.plugins.data.program

import dev.zerotermux.environment.EnvironmentStatus
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.RuntimeProfile
import dev.zerotermux.plugins.InstalledPlugin
import dev.zerotermux.plugins.PluginCapability
import dev.zerotermux.plugins.PluginKind
import dev.zerotermux.plugins.PluginRequest
import dev.zerotermux.plugins.ProgramKey
import dev.zerotermux.plugins.ProgramLimits
import dev.zerotermux.plugins.ProgramStartReason
import dev.zerotermux.plugins.data.PluginRegionRegistry
import dev.zerotermux.plugins.data.PluginRuntime
import dev.zerotermux.plugins.data.PluginScriptLaunch
import dev.zerotermux.plugins.data.PluginScriptProtocol
import dev.zerotermux.plugins.data.PluginScriptRunner
import dev.zerotermux.plugins.data.rpc.RPC_MAX_LINE_BYTES
import dev.zerotermux.plugins.region.RegionCatalog
import dev.zerotermux.plugins.region.RegionContracts
import dev.zerotermux.plugins.scriptWireName
import dev.zerotermux.runtime.data.OutputBuffer
import dev.zerotermux.runtime.data.ProcessOutputDrain
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import org.json.JSONArray
import org.json.JSONObject

/**
 * Pids of program processes, kept in a file so the next app process can end what this one
 * left behind (spec 3.5): the pid with its /proc start time, per instance. Entries are
 * removed when a process ends; whatever is left at startup belongs to a dead app.
 */
internal class ProgramLedger(private val file: File) {
    private val lock = Any()

    fun add(key: ProgramKey, pid: Long, startTime: Long?) = synchronized(lock) {
        file.appendText("${key.pluginId}\t${key.environmentId}\t$pid\t${startTime ?: ""}\n")
    }

    fun remove(pid: Long) = synchronized(lock) {
        if (!file.isFile) return@synchronized
        val kept = file.readLines().filterNot { it.split('\t').getOrNull(2) == pid.toString() }
        file.writeText(kept.joinToString("") { it + "\n" })
    }

    /** Ends every process still listed and empties the ledger; call once at app start. */
    fun killLeftovers() = synchronized(lock) {
        if (!file.isFile) return@synchronized
        for (line in file.readLines()) {
            val parts = line.split('\t')
            val pid = parts.getOrNull(2)?.toLongOrNull() ?: continue
            PluginScriptRunner.killLeftover(pid, parts.getOrNull(3)?.toLongOrNull())
        }
        file.delete()
    }
}

/** A real program process: a spawned engine whose pipes carry the protocol. */
internal class SpawnedProgram(
    private val spawned: PluginScriptRunner.Spawned,
    private val scope: CoroutineScope,
    private val ledger: ProgramLedger?,
    private val key: ProgramKey,
) : ProgramProcess {
    private val stderr = OutputBuffer(PluginScriptProtocol.STDERR_TAIL_BYTES, keepTail = true)
    private val terminated = AtomicBoolean(false)
    private var outDrain: ProcessOutputDrain? = null
    private var errDrain: ProcessOutputDrain? = null

    override val stderrTail: String get() = stderr.text()

    init {
        spawned.pid?.let { ledger?.add(key, it, spawned.identityStartTime) }
    }

    override fun start(onBytes: (ByteArray, Int, Int) -> Unit, onEnded: (Int?) -> Unit) {
        outDrain = ProcessOutputDrain(spawned.process.inputStream, onBytes).also { it.start() }
        errDrain = ProcessOutputDrain(spawned.process.errorStream, stderr::accept).also { it.start() }
        // A program waits for its exit for as long as it lives, so the wait gets a thread of the
        // blocking-friendly pool: on the default one, as many live programs as cores starve every
        // other coroutine of the app, and the next session open never returns.
        scope.launch(Dispatchers.IO) {
            val code = runInterruptible { spawned.process.waitFor() }
            outDrain?.finish()
            errDrain?.finish()
            spawned.pid?.let { ledger?.remove(it) }
            onEnded(code)
        }
    }

    override fun write(bytes: ByteArray) {
        val out = spawned.process.outputStream
        out.write(bytes)
        out.flush()
    }

    override fun closeInput() {
        try {
            spawned.process.outputStream.close()
        } catch (e: IOException) {
            // Already closed or broken: the program is gone or going, which is what we want.
        }
    }

    override suspend fun terminate(): IOException? {
        if (!terminated.compareAndSet(false, true)) return null
        return PluginScriptRunner.PersistentScriptCall(
            spawned,
            MutableSharedFlow(),
            MutableSharedFlow(),
        ).close()
    }
}

/**
 * Starts program processes in environments through the plugin runtime's own launch path
 * ([PluginRuntime.scriptSpec]: the same binds, sealed permissions and chroot rules as every
 * plugin script), and builds the `initialize` parameters.
 */
internal class RuntimeProgramLauncher(
    private val runtime: PluginRuntime,
    private val scope: CoroutineScope,
    private val plugins: () -> List<InstalledPlugin>,
    private val environments: () -> List<LinuxEnvironment>,
    private val profileOf: (LinuxEnvironment) -> RuntimeProfile?,
    private val registry: PluginRegionRegistry,
    private val ledger: ProgramLedger?,
    private val limits: ProgramLimits,
    private val hostVersionCode: Int,
    private val hostVersionName: String,
    private val catalog: RegionCatalog = RegionContracts.catalog,
    /** One stream link's time per chunk, told at the handshake; null while stream rewriting is not offered. */
    private val streamLinkBudgetMs: Long? = null,
) : ProgramLauncher {

    override suspend fun launch(key: ProgramKey, reason: ProgramStartReason): ProgramLaunch? {
        val plugin = plugins().firstOrNull { it.id == key.pluginId } ?: return null
        val environment = environments().firstOrNull { it.id == key.environmentId } ?: return null
        val script = plugin.manifest.contributions.program?.script ?: return null
        return start(plugin, environment, script, "program", reason)
    }

    /** One-shot process of [script] for a region call: `initialize` mode `once`, then one request, then exit. */
    suspend fun launchOnce(
        plugin: InstalledPlugin,
        environment: LinuxEnvironment,
        script: String,
        reason: ProgramStartReason,
    ): ProgramLaunch? = start(plugin, environment, script, "once", reason)

    private suspend fun start(
        plugin: InstalledPlugin,
        environment: LinuxEnvironment,
        script: String,
        mode: String,
        reason: ProgramStartReason,
    ): ProgramLaunch? {
        val profile = profileOf(environment)
        val request = runtime.pluginRequest(
            environment, profile, PluginKind.Action, emptyMap(),
        )
        val info = request.environment
        val variables = linkedMapOf(
            "ZT_PROTOCOL" to "3",
            "ZT_MODE" to mode,
            "ZT_LOCALE" to request.locale,
            "ZT_ENV_ID" to info.id.toString(),
            "ZT_OS_ID" to info.os.id,
            "ZT_OS_ID_LIKE" to info.os.idLike.joinToString(" "),
            "ZT_OS_VERSION_ID" to (info.os.versionId ?: ""),
            "ZT_RUNTIME" to info.runtime.scriptWireName,
            "ZT_ROOT" to if (info.root) "1" else "0",
        )
        val spec = runtime.scriptSpec(plugin, environment, profile, script, variables) ?: return null
        val spawned = PluginScriptRunner.spawn(spec)
        val process = SpawnedProgram(spawned, scope, ledger, ProgramKey(plugin.id, environment.id))
        return ProgramLaunch(process, initializeParams(plugin, environment, request, reason, mode))
    }

    private fun initializeParams(
        plugin: InstalledPlugin,
        environment: LinuxEnvironment,
        request: PluginRequest,
        reason: ProgramStartReason,
        mode: String,
    ): JSONObject {
        val info = request.environment
        val start = JSONObject().put("kind", reason.wireKind)
        if (reason is ProgramStartReason.Region) start.put("region", reason.region.toString())
        val declarations = JSONArray()
        // Regions declared with a script are handled by one-shot runs of that script; the program never sees them.
        val scripted = plugin.manifest.intercepts.filter { it.script != null }.mapTo(HashSet()) { it.region }
        for (declaration in registry.declarations(plugin.id)) {
            if (declaration.region in scripted) continue
            declarations.put(
                JSONObject()
                    .put("region", declaration.region.toString())
                    .put("may", JSONArray(declaration.may.map { it.wireName }))
                    .put("order", declaration.order.wireName)
                    .put("experimental", declaration.experimental)
                    .put("category", catalog.find(declaration.region)?.category?.wireName ?: "")
                    .put("suspended", false),
            )
        }
        return JSONObject()
            .put("protocol", 3)
            .put("mode", mode)
            .put("startReason", start)
            .put(
                "host",
                JSONObject().put("versionCode", hostVersionCode).put("versionName", hostVersionName)
                    .put("locale", request.locale),
            )
            .put(
                "plugin",
                JSONObject().put("id", plugin.id).put("version", plugin.manifest.version)
                    .put("dir", PluginScriptLaunch.guestPluginDir(environment.runtime, plugin.id))
                    .put("dataDir", PluginScriptLaunch.guestDataDir(environment.runtime, plugin.id)),
            )
            .put(
                "environment",
                JSONObject().put("id", info.id)
                    .put("name", environment.customName ?: environment.distribution.name)
                    .put(
                        "os",
                        JSONObject().put("id", info.os.id).put("idLike", JSONArray(info.os.idLike))
                            .put("versionId", info.os.versionId ?: JSONObject.NULL),
                    )
                    .put("runtime", info.runtime.scriptWireName)
                    .put("root", info.root)
                    .put("state", stateWord(environment.status)),
            )
            .put("capabilities", JSONArray(capabilityWords(plugin)))
            .put("declarations", declarations)
            .put(
                "limits",
                JSONObject().put("maxLineBytes", RPC_MAX_LINE_BYTES).put("linkBudgetMs", 2000)
                    .put("chainBudgetMs", 5000).put("streamLinkBudgetMs", streamLinkBudgetMs ?: JSONObject.NULL)
                    .put("handshakeTimeoutMs", limits.handshakeTimeoutMs)
                    .put("idleStopMs", limits.idleStopMs).put("maxInFlight", 16),
            )
    }

    /** The words the manifest's capability sets stand for; schema 3's extra words join here. */
    private fun capabilityWords(plugin: InstalledPlugin): List<String> {
        val manifest = plugin.manifest
        val executing = manifest.capabilities.map {
            when (it) {
                PluginCapability.Network -> "network"
                PluginCapability.ModifyFiles -> "modify-files"
                PluginCapability.Background -> "background"
            }
        }
        val environment = if (manifest.modifyEnvironment) listOf("modify-environment") else emptyList()
        return executing + environment + manifest.hostCapabilities.map { it.wireName } +
            manifest.schema3Capabilities.map { it.wireName }
    }

    private fun stateWord(status: EnvironmentStatus) = environmentStateWord(status)
}

/** The `state` word of protocol 3 for an environment's status (spec 2.8). */
internal fun environmentStateWord(status: EnvironmentStatus): String = when (status) {
    EnvironmentStatus.Running -> "running"
    EnvironmentStatus.Starting -> "starting"
    EnvironmentStatus.Failed -> "failed"
    EnvironmentStatus.Stopped, EnvironmentStatus.Ready -> "stopped"
}
