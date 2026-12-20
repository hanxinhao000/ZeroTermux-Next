package dev.zerotermux.plugins.data

import dev.zerotermux.environment.Distribution
import dev.zerotermux.environment.EnvironmentStatus
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.OsReleaseInfo
import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.plugins.InstalledPlugin
import dev.zerotermux.plugins.LocalizedText
import dev.zerotermux.plugins.PluginCallResult
import dev.zerotermux.plugins.PluginContributions
import dev.zerotermux.plugins.PluginHookEvent
import dev.zerotermux.plugins.PluginManifest
import dev.zerotermux.plugins.PluginRequires
import dev.zerotermux.plugins.PluginResponse
import dev.zerotermux.plugins.PluginSessionContext
import dev.zerotermux.plugins.RuntimeContribution
import dev.zerotermux.plugins.region.RegionCallOrigin
import dev.zerotermux.plugins.region.RegionContracts
import dev.zerotermux.plugins.region.RegionId
import dev.zerotermux.plugins.runs.HookTraceOutcome
import org.json.JSONObject
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CompletableJob
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The region chain executor with schema 2 hooks as its only links: which hooks run for
 * which call, in what order, when, and how a slow, failing or repair-mode call behaves.
 */
class PluginRegionChainsTest {

    private val start = RegionContracts.EnvironmentStart.id
    private val stop = RegionContracts.EnvironmentStop.id
    private val create = RegionContracts.EnvironmentCreate.id
    private val open = RegionContracts.SessionOpen.id

    private val debian = LinuxEnvironment(
        id = 7,
        distribution = Distribution.Debian,
        runtime = RuntimeKind.PRoot,
        status = EnvironmentStatus.Stopped,
        osRelease = OsReleaseInfo(id = "debian"),
    )

    private fun text(en: String) = LocalizedText(mapOf("en" to en))

    private fun plugin(
        id: String,
        vararg hooks: PluginHookEvent,
        enabled: Boolean = true,
        scope: Set<Long>? = null,
        environments: Set<String>? = null,
        root: Boolean = false,
        runtime: Boolean = false,
    ) = InstalledPlugin(
        manifest = PluginManifest(
            id = id,
            version = "1.0.0",
            minAppVersion = 1,
            name = text(id),
            summary = text("Summary"),
            description = text("Description"),
            developer = "Example",
            license = "Apache-2.0",
            sourceUrl = "https://example.com/source",
            environments = environments,
            capabilities = emptySet(),
            requires = PluginRequires(root = root),
            contributions = PluginContributions(
                hooks = hooks.associateWith { "hooks/${it.wireName}.sh" },
                runtimes = if (runtime) {
                    listOf(RuntimeContribution("rt", text("Runtime"), "rt/c.sh", "rt/s.sh", "rt/x.sh", "rt/q.sh"))
                } else {
                    emptyList()
                },
            ),
        ),
        previousVersion = null,
        enabled = enabled,
        environments = scope,
    )

    /** Every hook script run, as `<plugin> <event>`, with the timeout and session each one got. */
    private class Runs {
        val log = CopyOnWriteArrayList<String>()
        val timeouts = CopyOnWriteArrayList<Long>()
        val sessions = CopyOnWriteArrayList<PluginSessionContext?>()

        /** Per plugin id, what its script does instead of answering at once. */
        val behavior = mutableMapOf<String, suspend () -> Unit>()

        val script = HookScript { plugin, _, _, event, script, timeoutMs, session ->
            behavior[plugin.id]?.invoke()
            log += "${plugin.id} ${event.wireName}"
            timeouts += timeoutMs
            sessions += session
            assertEquals("hooks/${event.wireName}.sh", script)
            PluginCallResult.Responded(PluginResponse(ok = true))
        }
    }

    private class Setup(
        val runs: Runs,
        val plugins: MutableStateFlow<List<InstalledPlugin>>,
        val job: CompletableJob,
        val chains: PluginRegionChains,
    ) {
        /** Waits for every asynchronous hook run [PluginRegionChains.completed] launched. */
        suspend fun settle() = withTimeout(10_000) { job.children.toList().joinAll() }

        /** One person-origin call whose arguments no flow in these tests looks at; returns what [implementation] returned. */
        @Suppress("UNCHECKED_CAST")
        suspend fun <R> call(region: RegionId, environment: LinuxEnvironment, implementation: suspend () -> R): R {
            var produced: Any? = null
            chains.call(RegionCall(region, environment, RegionCallOrigin.Person, JSONObject())) {
                produced = implementation()
                JSONObject()
            }
            return produced as R
        }
    }

    private fun setup(
        vararg plugins: InstalledPlugin,
        timeoutMs: Long = PluginLifecycleHooks.HOOK_TIMEOUT_MS,
        repairMode: Boolean = false,
    ): Setup {
        val runs = Runs()
        val list = MutableStateFlow(plugins.toList())
        val job = SupervisorJob()
        val chains = PluginRegionChains(
            plugins = list,
            profiles = MutableStateFlow(emptyList()),
            hooks = PluginLifecycleHooks(runs.script, timeoutMs),
            scope = CoroutineScope(job + Dispatchers.Default),
            repairMode = { repairMode },
        )
        return Setup(runs, list, job, chains)
    }

    @Test
    fun `a plugin list not scanned yet does not lift suspensions`() {
        val breaker = PluginRegionBreaker()
        val plugin = "dev.example.a"
        repeat(PluginRegionBreaker.CONSECUTIVE_LIMIT) { breaker.observe(plugin, start, HookTraceOutcome.Timeout) }
        assertTrue(breaker.isSuspended(plugin, start))
        // A new process holds an empty list until the first scan; reading it as "uninstalled" lifted suspensions.
        val chains = PluginRegionChains(
            plugins = MutableStateFlow(emptyList()),
            profiles = MutableStateFlow(emptyList()),
            hooks = PluginLifecycleHooks(Runs().script),
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
            breaker = breaker,
        )
        chains.refresh()
        assertTrue(breaker.isSuspended(plugin, start))
    }

    @Test
    fun `before hooks run in plugin id order and finish before the implementation`() = runBlocking {
        val s = setup(
            plugin("dev.example.a", PluginHookEvent.EnvironmentBeforeStart),
            plugin("dev.example.b", PluginHookEvent.EnvironmentBeforeStart, PluginHookEvent.EnvironmentStarted),
            plugin("dev.example.c", PluginHookEvent.EnvironmentStarted),
        )
        val result = s.call(start, debian) {
            s.runs.log += "implementation"
            42
        }
        assertEquals(42, result)
        assertEquals(
            listOf("dev.example.a environment.beforeStart", "dev.example.b environment.beforeStart", "implementation"),
            s.runs.log,
        )
    }

    @Test
    fun `after hooks run once in plugin id order and nothing waits for them`() = runBlocking {
        val s = setup(
            plugin("dev.example.a", PluginHookEvent.EnvironmentStarted),
            plugin("dev.example.b", PluginHookEvent.EnvironmentStarted),
        )
        val release = CompletableDeferred<Unit>()
        s.runs.behavior["dev.example.a"] = { release.await() }
        s.chains.completed(start, debian)
        // completed() came back while the first hook is still running.
        assertEquals(emptyList<String>(), s.runs.log)
        release.complete(Unit)
        s.settle()
        assertEquals(listOf("dev.example.a environment.started", "dev.example.b environment.started"), s.runs.log)
    }

    @Test
    fun `each region and moment runs its own hook and nothing else`() = runBlocking {
        val s = setup(plugin("dev.example.all", *PluginHookEvent.entries.toTypedArray()))
        val session = PluginSessionContext("shell", debian.id)

        s.call(start, debian) {}
        s.call(stop, debian) {}
        // No schema 2 hook observes these calls before their implementation.
        s.call(create, debian) {}
        s.call(open, debian) {}
        assertEquals(listOf("dev.example.all environment.beforeStart", "dev.example.all environment.beforeStop"), s.runs.log)

        s.runs.log.clear()
        s.chains.completed(create, debian)
        s.settle()
        s.chains.completed(start, debian)
        s.settle()
        s.chains.completed(open, debian, session)
        s.settle()
        // Nothing observes a stop after it completed.
        s.chains.completed(stop, debian)
        s.settle()
        assertEquals(
            listOf(
                "dev.example.all environment.created",
                "dev.example.all environment.started",
                "dev.example.all session.opened",
            ),
            s.runs.log,
        )
        assertEquals(session, s.runs.sessions.last())
    }

    @Test
    fun `every hook gets the ten second timeout`() = runBlocking {
        val s = setup(plugin("dev.example.a", PluginHookEvent.EnvironmentBeforeStart, PluginHookEvent.EnvironmentStarted))
        assertEquals(10_000L, PluginLifecycleHooks.HOOK_TIMEOUT_MS)
        s.call(start, debian) {}
        s.chains.completed(start, debian)
        s.settle()
        assertEquals(listOf(10_000L, 10_000L), s.runs.timeouts)
    }

    @Test
    fun `a hook that hangs is cut off and the others and the call go on`() = runBlocking {
        val s = setup(
            plugin("dev.example.a", PluginHookEvent.EnvironmentBeforeStart),
            plugin("dev.example.b", PluginHookEvent.EnvironmentBeforeStart),
            timeoutMs = 50,
        )
        s.runs.behavior["dev.example.a"] = { awaitCancellation() }
        val began = System.nanoTime()
        s.call(start, debian) { s.runs.log += "implementation" }
        val tookMs = (System.nanoTime() - began) / 1_000_000
        assertEquals(listOf("dev.example.b environment.beforeStart", "implementation"), s.runs.log)
        // The script's own timeout plus the one second the host allows on top of it.
        assertTrue("took $tookMs ms", tookMs in 1_000L..5_000L)
    }

    @Test
    fun `a failing hook does not stop the others or the call`() = runBlocking {
        val s = setup(
            plugin("dev.example.a", PluginHookEvent.EnvironmentBeforeStop),
            plugin("dev.example.b", PluginHookEvent.EnvironmentBeforeStop),
        )
        s.runs.behavior["dev.example.a"] = { throw IllegalStateException("broken hook") }
        s.call(stop, debian) { s.runs.log += "implementation" }
        assertEquals(listOf("dev.example.b environment.beforeStop", "implementation"), s.runs.log)
    }

    @Test
    fun `repair mode runs no hook but still runs the call`() = runBlocking {
        val s = setup(plugin("dev.example.all", *PluginHookEvent.entries.toTypedArray()), repairMode = true)
        val result = s.call(start, debian) { "started" }
        s.chains.completed(start, debian)
        s.chains.completed(create, debian)
        s.chains.completed(open, debian, PluginSessionContext(null, debian.id))
        s.settle()
        assertEquals("started", result)
        assertEquals(emptyList<String>(), s.runs.log)
        assertEquals(0, s.job.children.count())
    }

    @Test
    fun `only enabled plugins that apply to the environment take part`() = runBlocking {
        val termux = debian.copy(id = 8, distribution = Distribution.Termux, runtime = RuntimeKind.Termux, osRelease = OsReleaseInfo.TERMUX)
        val s = setup(
            plugin("dev.example.applies", PluginHookEvent.EnvironmentBeforeStart),
            plugin("dev.example.disabled", PluginHookEvent.EnvironmentBeforeStart, enabled = false),
            plugin("dev.example.elsewhere", PluginHookEvent.EnvironmentBeforeStart, scope = setOf(99L)),
            plugin("dev.example.alpine", PluginHookEvent.EnvironmentBeforeStart, environments = setOf("alpine")),
            plugin("dev.example.root", PluginHookEvent.EnvironmentBeforeStart, root = true),
        )
        s.call(start, debian) {}
        // PRoot runs scripts as root by default; Termux never does.
        s.call(start, termux) {}
        assertEquals(
            listOf(
                "dev.example.applies environment.beforeStart",
                "dev.example.root environment.beforeStart",
                "dev.example.applies environment.beforeStart",
            ),
            s.runs.log,
        )
    }

    @Test
    fun `no hook runs where plugin scripts cannot run`() = runBlocking {
        val s = setup(plugin("dev.example.a", PluginHookEvent.EnvironmentBeforeStart, PluginHookEvent.EnvironmentStarted))
        val avf = debian.copy(runtime = RuntimeKind.Avf)
        s.call(start, avf) {}
        s.chains.completed(start, avf)
        s.settle()
        assertEquals(emptyList<String>(), s.runs.log)
    }

    @Test
    fun `each call sees the plugins as they are at that moment`() = runBlocking {
        val a = plugin("dev.example.a", PluginHookEvent.EnvironmentBeforeStart)
        val b = plugin("dev.example.b", PluginHookEvent.EnvironmentBeforeStart)
        val s = setup(a)
        s.call(start, debian) {}
        s.plugins.value = listOf(a, b)
        s.call(start, debian) {}
        s.plugins.value = listOf(a.copy(enabled = false), b)
        s.call(start, debian) {}
        s.plugins.value = emptyList()
        s.call(start, debian) {}
        assertEquals(
            listOf(
                "dev.example.a environment.beforeStart",
                "dev.example.a environment.beforeStart",
                "dev.example.b environment.beforeStart",
                "dev.example.b environment.beforeStart",
            ),
            s.runs.log,
        )
    }

    @Test
    fun `runtime plugins keep their hooks and their place in plugin id order`() = runBlocking {
        // Their links in the start region also replace; two of them applying must not drop
        // either hook, and the replacing role must not move the hook behind other plugins.
        val s = setup(
            plugin("dev.example.a", PluginHookEvent.EnvironmentBeforeStart, runtime = true),
            plugin("dev.example.b", PluginHookEvent.EnvironmentBeforeStart),
            plugin("dev.example.c", PluginHookEvent.EnvironmentBeforeStart, runtime = true),
        )
        s.call(start, debian) {}
        assertEquals(
            listOf(
                "dev.example.a environment.beforeStart",
                "dev.example.b environment.beforeStart",
                "dev.example.c environment.beforeStart",
            ),
            s.runs.log,
        )
    }

    @Test
    fun `a new process does not read the plugin list as empty before its first scan`() = runBlocking {
        // A cold start: the list is empty until the scan publishes it, and the awaited scan is
        // what says whether any plugin is installed.
        val list = MutableStateFlow<List<InstalledPlugin>>(emptyList())
        val scanned = CompletableDeferred<Unit>()
        val runs = Runs()
        val chains = PluginRegionChains(
            plugins = list,
            profiles = MutableStateFlow(emptyList()),
            hooks = PluginLifecycleHooks(runs.script),
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
            repairMode = { false },
            awaitLoaded = { scanned.await() },
        )
        val call = async(Dispatchers.Default) {
            chains.call(RegionCall(start, debian, RegionCallOrigin.Person, JSONObject())) { JSONObject() }
        }
        delay(200)
        assertEquals(false, call.isCompleted)
        list.value = listOf(plugin("dev.example.a", PluginHookEvent.EnvironmentBeforeStart))
        scanned.complete(Unit)
        withTimeout(10_000) { call.await() }
        assertEquals(listOf("dev.example.a environment.beforeStart"), runs.log)
    }
}
