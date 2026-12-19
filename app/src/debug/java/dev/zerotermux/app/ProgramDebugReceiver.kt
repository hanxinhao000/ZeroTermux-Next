package dev.zerotermux.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import dev.zerotermux.BuildConfig
import dev.zerotermux.environment.data.EnvironmentListing
import dev.zerotermux.environment.data.RuntimeProfiles
import dev.zerotermux.environment.profileFor
import dev.zerotermux.plugins.ProgramKey
import dev.zerotermux.plugins.ProgramLimits
import dev.zerotermux.plugins.ProgramSpec
import dev.zerotermux.plugins.ProgramStartReason
import dev.zerotermux.plugins.ProgramUnavailableReason
import dev.zerotermux.plugins.data.PluginHosts
import dev.zerotermux.plugins.data.PluginRegionRegistry
import dev.zerotermux.plugins.data.PluginRuntime
import dev.zerotermux.plugins.data.program.ProgramCall
import dev.zerotermux.plugins.data.program.ProgramConditions
import dev.zerotermux.plugins.data.program.ProgramInstances
import dev.zerotermux.plugins.data.program.ProgramLedger
import dev.zerotermux.plugins.data.program.RuntimeProgramLauncher
import dev.zerotermux.plugins.data.rpc.RpcResult
import dev.zerotermux.plugins.region.RegionBehavior
import dev.zerotermux.plugins.region.RegionDeclaration
import dev.zerotermux.plugins.region.RegionId
import dev.zerotermux.plugins.region.RegionOrder
import dev.zerotermux.plugins.region.RegionSource
import java.io.File
import kotlin.concurrent.thread
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject

/**
 * Debug-build-only driver for protocol 3 program instances, until schema 3 manifests can
 * declare a program: `adb shell am broadcast -a dev.zerotermux.debug.PROGRAM --es op ...`
 * runs one op and writes the outcome as JSON to `files/program-debug-result.json`.
 * The script of the program is the installed plugin's `bin/main.sh`.
 *
 * Ops: `init` (`idleMs`) rebuilds the harness; `install` (`file`) installs a `.ztplugin`;
 * `start` / `stop` / `restart` (`plugin`, `env`); `call` (`plugin`, `env`, `method`,
 * `timeoutMs`); `state` (`plugin`, `env`).
 */
class ProgramDebugReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val pending = goAsync()
        val app = context.applicationContext
        thread {
            val result = try {
                runBlocking { run(app, intent) }
            } catch (e: Exception) {
                JSONObject().put("error", "${e.javaClass.simpleName}: ${e.message}")
            }
            File(app.filesDir, RESULT_FILE).writeText(result.toString())
            pending.finish()
        }
    }

    private suspend fun run(app: Context, intent: Intent): JSONObject {
        val op = intent.getStringExtra("op") ?: return JSONObject().put("error", "no op")
        if (op == "init") {
            build(app, intent.getLongExtra("idleMs", 300_000))
            return JSONObject().put("ok", true)
        }
        if (op == "install") {
            val result = PluginHosts.store(app).importPackage(File(intent.getStringExtra("file")!!))
            return JSONObject().put("install", result.toString())
        }
        val harness = harness ?: build(app, 300_000)
        val key = ProgramKey(intent.getStringExtra("plugin")!!, intent.getLongExtra("env", 0))
        val instance = harness.instances.instance(key)
        return when (op) {
            "start" -> {
                harness.registry.declare(
                    key.pluginId, 1L,
                    listOf(RegionDeclaration(OPEN, setOf(RegionBehavior.Observe), RegionOrder.Normal, RegionSource.Schema3)),
                )
                JSONObject().put("start", instance.ensureRunning(ProgramStartReason.Call).toString())
                    .put("state", instance.state.value.toString())
            }
            "stop" -> {
                instance.stop()
                JSONObject().put("state", instance.state.value.toString())
            }
            "restart" -> JSONObject().put("start", instance.restart().toString())
            "call" -> {
                val call = instance.call(
                    intent.getStringExtra("method") ?: "echo", JSONObject(),
                    intent.getLongExtra("timeoutMs", 15_000),
                )
                JSONObject().put("call", describe(call))
            }
            else -> JSONObject()
        }.put("state", instance.state.value.toString())
            .put("links", JSONArray(harness.registry.registrations(OPEN).map { "${it.pluginId}@${it.environmentId}" }))
            .put("runs", JSONArray(harness.runs.map { "${it.end} handshake=${it.handshakeMs}ms stderr=${it.stderrTail.take(200)}" }))
    }

    private fun describe(call: ProgramCall): String = when (call) {
        is ProgramCall.NotStarted -> "not started: ${call.start}"
        is ProgramCall.Answered -> when (val r = call.result) {
            is RpcResult.Ok -> "ok ${r.result}"
            else -> r.toString()
        }
    }

    private class Harness(
        val instances: ProgramInstances,
        val registry: PluginRegionRegistry,
        val runs: MutableList<dev.zerotermux.plugins.ProgramRun>,
    )

    private fun build(app: Context, idleMs: Long): Harness {
        val registry = PluginRegionRegistry()
        val runs = java.util.Collections.synchronizedList(mutableListOf<dev.zerotermux.plugins.ProgramRun>())
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val runtime = PluginRuntime(app)
        val backend = EnvironmentListing.backend(app)
        val profiles = RuntimeProfiles.store(app)
        val limits = ProgramLimits(idleStopMs = idleMs)
        val launcher = RuntimeProgramLauncher(
            runtime = runtime,
            scope = scope,
            plugins = { PluginHosts.store(app).plugins.value },
            environments = { backend.snapshot.value.environments },
            profileOf = { profiles.profiles.value.profileFor(it) },
            scriptOf = { "bin/main.sh" },
            registry = registry,
            ledger = ProgramLedger(File(app.filesDir, "program-ledger.txt")),
            limits = limits,
            hostVersionCode = BuildConfig.VERSION_CODE,
            hostVersionName = BuildConfig.VERSION_NAME,
        )
        val conditions = object : ProgramConditions {
            override fun blocker(key: ProgramKey): ProgramUnavailableReason? = null
            override fun programs(environmentId: Long): List<ProgramSpec> = emptyList()
            override fun declaresBackground(pluginId: String) = true
        }
        return Harness(
            ProgramInstances(scope, launcher, registry, object : dev.zerotermux.plugins.data.program.ProgramApi {}, conditions, limits, listener = { runs += it }),
            registry,
            runs,
        ).also { harness = it }
    }

    private companion object {
        const val RESULT_FILE = "program-debug-result.json"
        val OPEN = RegionId("session.open", 1)

        @Volatile
        var harness: Harness? = null
    }
}
