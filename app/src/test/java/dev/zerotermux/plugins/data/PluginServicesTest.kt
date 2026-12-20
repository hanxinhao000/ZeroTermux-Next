package dev.zerotermux.plugins.data

import java.io.File
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import dev.zerotermux.environment.Distribution
import dev.zerotermux.environment.EnvironmentSnapshot
import dev.zerotermux.environment.EnvironmentStatus
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.environment.RuntimeProfile
import dev.zerotermux.environment.OsReleaseInfo
import dev.zerotermux.plugins.InstalledPlugin
import dev.zerotermux.plugins.LocalizedText
import dev.zerotermux.plugins.PluginContributions
import dev.zerotermux.plugins.PluginEnvironmentInfo
import dev.zerotermux.plugins.PluginKind
import dev.zerotermux.plugins.PluginManifest
import dev.zerotermux.plugins.PluginRequest
import dev.zerotermux.plugins.PluginRequires
import dev.zerotermux.plugins.PluginScriptEvent
import dev.zerotermux.plugins.PluginServiceKey
import dev.zerotermux.plugins.PluginServiceState
import dev.zerotermux.plugins.ServiceContribution
import dev.zerotermux.plugins.ScriptFailureKind
import dev.zerotermux.plugins.openablePluginUri
import dev.zerotermux.runtime.LaunchSpec

private fun testEnv(
    id: Long = 7,
    status: EnvironmentStatus = EnvironmentStatus.Running,
    storageBytes: Long? = 1_000_000_000L,
) = LinuxEnvironment(
    id = id,
    distribution = Distribution.Debian,
    runtime = RuntimeKind.PRoot,
    storageBytes = storageBytes,
    status = status,
)

private fun testService(id: String = "web", script: String = "svc/web.sh") =
    ServiceContribution(id, LocalizedText(mapOf("en" to "Web")), script)

private fun testPlugin(
    id: String = "dev.example.svc",
    enabled: Boolean = true,
    services: List<ServiceContribution> = listOf(testService()),
) = InstalledPlugin(
    manifest = PluginManifest(
        id = id,
        version = "1.0.0",
        minAppVersion = 1,
        name = LocalizedText(mapOf("en" to "Svc")),
        summary = LocalizedText(mapOf("en" to "S")),
        description = LocalizedText(mapOf("en" to "D")),
        developer = "T",
        license = "MIT",
        sourceUrl = "https://example.com",
        environments = null,
        capabilities = emptySet(),
        requires = PluginRequires(),
        contributions = PluginContributions(services = services),
    ),
    previousVersion = null,
    enabled = enabled,
    environments = null,
)

private fun testKey(envId: Long = 7, serviceId: String = "web", pluginId: String = "dev.example.svc") =
    PluginServiceKey(envId, pluginId, serviceId)

/** The encoded request the runner tests feed scripts that never read it. */
private val TEST_REQUEST_JSON = PluginScriptProtocol.encodeRequest(
    PluginRequest(
        kind = PluginKind.ServiceStart,
        locale = "en",
        environment = PluginEnvironmentInfo(7, OsReleaseInfo.EMPTY, RuntimeKind.PRoot, root = true),
    ),
)

private fun shSpec(script: String): LaunchSpec {
    // The runner execs this path directly; hosts without a POSIX shell skip the test.
    assumeTrue("/bin/sh is required", File("/bin/sh").canExecute())
    return LaunchSpec(
        executable = "/bin/sh",
        arguments = listOf("-c", script),
        environment = emptyMap(),
        workingDirectory = System.getProperty("java.io.tmpdir"),
    )
}

/**
 * A [PluginServiceBackend] whose `service.start` really runs the script through
 * [PluginScriptRunner.runPersistent], so event lines and process exits behave
 * exactly like production; `service.stop` is only recorded.
 */
private class FakeBackend : PluginServiceBackend {
    data class Started(
        val pluginId: String,
        val serviceId: String,
        val script: String,
        val environment: LinuxEnvironment,
    )
    data class Stopped(val pluginId: String, val serviceId: String, val environment: LinuxEnvironment)

    val supportedEnvs = mutableSetOf<Long>()
    val starts = mutableListOf<Started>()
    val stops = mutableListOf<Stopped>()

    /** The script `service.start` runs; [startResult] overrides it when set. */
    var startScript = DEFAULT_START_SCRIPT
    var startResult: PluginRuntimeCall? = null

    override fun supportsScripts(environment: LinuxEnvironment): Boolean =
        environment.id in supportedEnvs

    override suspend fun startService(
        plugin: InstalledPlugin,
        environment: LinuxEnvironment,
        profile: RuntimeProfile?,
        service: ServiceContribution,
        onEvent: (PluginScriptEvent) -> Unit,
    ): PluginRuntimeCall {
        starts += Started(plugin.id, service.id, service.script, environment)
        startResult?.let { return it }
        val result = PluginScriptRunner.runPersistent(
            shSpec(startScript),
            PluginScriptProtocol.encodeRequest(
                PluginRequest(
                    kind = PluginKind.ServiceStart,
                    locale = "en",
                    environment = PluginEnvironmentInfo(
                        id = environment.id,
                        os = environment.osRelease ?: OsReleaseInfo.EMPTY,
                        runtime = environment.runtime,
                        root = true,
                    ),
                ),
            ),
            responseTimeoutMs = 10_000,
            onEvent = onEvent,
        )
        return when (result) {
            is PluginScriptRunner.PersistentScriptResult.Ready ->
                PluginRuntimeCall.Ready(result.response, result.call)
            is PluginScriptRunner.PersistentScriptResult.Failed -> PluginRuntimeCall.Failed(
                result.failure.kind,
                result.failure.response?.error ?: result.failure.response?.message,
            )
        }
    }

    override suspend fun stopService(
        plugin: InstalledPlugin,
        environment: LinuxEnvironment,
        profile: RuntimeProfile?,
        service: ServiceContribution,
    ) {
        stops += Stopped(plugin.id, service.id, environment)
    }

    private companion object {
        const val DEFAULT_START_SCRIPT =
            """cat >/dev/null; printf '%s\n' '{"ok":true}'; exec sleep 30"""
    }
}

/**
 * A dispatcher that runs nothing until [runNext] pops the queue, so a test decides
 * exactly when each queued coroutine resumes — the window between an instance's
 * env snapshot and its start coroutine is otherwise a scheduling race.
 */
private class ManualDispatcher : CoroutineDispatcher() {
    private val queue = ConcurrentLinkedQueue<Runnable>()

    override fun dispatch(context: CoroutineContext, block: Runnable) {
        queue.add(block)
    }

    fun runNext() {
        queue.poll()?.run()
    }
}

/** Pumps [dispatcher] until [condition] holds; fails the test on timeout. */
private fun pumpUntil(dispatcher: ManualDispatcher, condition: () -> Boolean) {
    val deadline = System.currentTimeMillis() + 15_000
    while (!condition()) {
        assertTrue("timed out waiting for the service manager", System.currentTimeMillis() < deadline)
        dispatcher.runNext()
        Thread.sleep(1)
    }
}

private class Fixture(
    dispatcher: CoroutineDispatcher = Dispatchers.Default,
    /** False models a cold start whose first plugin scan has not finished yet. */
    scanned: Boolean = true,
) {
    val scope = CoroutineScope(SupervisorJob() + dispatcher)
    val environments = MutableStateFlow(EnvironmentSnapshot(emptyList()))
    val plugins = MutableStateFlow<List<InstalledPlugin>>(emptyList())
    val profiles = MutableStateFlow<List<RuntimeProfile>>(emptyList())
    val backend = FakeBackend()
    val loaded = CompletableDeferred<Unit>().apply { if (scanned) complete(Unit) }
    val manager = PluginServiceManager(
        backend, plugins, environments, profiles, scope,
        pluginsLoaded = { loaded.await() },
    )

    /** Ends every service of env 7 — the processes die with their calls — then the scope. */
    suspend fun shutdown() {
        runCatching { manager.stopEnvironment(testEnv()) }
        scope.cancel()
    }
}

/** POSIX shell gate for tests whose fake backend execs real scripts; call before anything runs. */
private fun assumeShell() {
    assumeTrue("/bin/sh is required", File("/bin/sh").canExecute())
}

/** The first state [serviceKey] reaches that satisfies [predicate]; null-safe on absent keys. */
private suspend fun awaitState(
    f: Fixture,
    serviceKey: PluginServiceKey,
    predicate: (PluginServiceState?) -> Boolean,
): PluginServiceState = withTimeout(15_000) {
    f.manager.states.first { predicate(it[serviceKey]) }[serviceKey]
        ?: error("state for $serviceKey vanished")
}

private suspend fun awaitRunning(f: Fixture, serviceKey: PluginServiceKey) {
    awaitState(f, serviceKey) { it is PluginServiceState.Running }
}

class PluginServicesTest {

    @get:org.junit.Rule
    val hostSignals = dev.zerotermux.verify.HostSignals()

    // region lifecycle

    @Test
    fun serviceStartsWhenItsEnvironmentRuns() = runBlocking {
        assumeShell()
        val f = Fixture()
        try {
            f.backend.supportedEnvs += 7
            f.plugins.value = listOf(testPlugin())
            f.environments.value = EnvironmentSnapshot(listOf(testEnv()))

            awaitRunning(f, testKey())
            assertEquals(1, f.backend.starts.size)
            assertEquals("svc/web.sh", f.backend.starts[0].script)
        } finally {
            f.shutdown()
        }
    }

    @Test
    fun serviceWaitsForTheFirstScanBeforeStarting() = runBlocking {
        assumeShell()
        // A cold start: the environment is already running when the manager is built, and
        // the plugin is on disk but not yet listed. Nothing may start before the scan ends,
        // because an empty list read first would stop or skip the service.
        val f = Fixture(scanned = false)
        try {
            f.backend.supportedEnvs += 7
            f.environments.value = EnvironmentSnapshot(listOf(testEnv()))
            f.plugins.value = listOf(testPlugin())

            delay(200)
            assertTrue(f.backend.starts.isEmpty())

            f.loaded.complete(Unit)
            awaitRunning(f, testKey())
            assertEquals(1, f.backend.starts.size)
        } finally {
            f.shutdown()
        }
    }

    @Test
    fun servicesForListsContributedServices() = runBlocking {
        val f = Fixture()
        try {
            f.plugins.value = listOf(
                testPlugin(services = listOf(testService("web"), testService("db", "svc/db.sh"))),
                testPlugin(id = "dev.example.off", enabled = false),
            )
            val entries = f.manager.servicesFor(testEnv())
            assertEquals(listOf("web", "db"), entries.map { it.service.id })
            assertEquals(testKey(serviceId = "db"), entries[1].key)
        } finally {
            f.shutdown()
        }
    }

    @Test
    fun environmentStopRunsServiceStopThenKills() = runBlocking {
        assumeShell()
        val f = Fixture()
        try {
            f.backend.supportedEnvs += 7
            f.plugins.value = listOf(testPlugin())
            f.environments.value = EnvironmentSnapshot(listOf(testEnv()))
            awaitRunning(f, testKey())

            f.manager.stopEnvironment(testEnv())

            assertEquals(1, f.backend.stops.size)
            assertEquals("web", f.backend.stops[0].serviceId)
            assertEquals(PluginServiceState.NotRunning, f.manager.states.value[testKey()])
        } finally {
            f.shutdown()
        }
    }

    @Test
    fun startServiceDoesNotRunWhenItsEnvironmentAlreadyStopped() = runBlocking {
        // The instance's env snapshot predates its start coroutine; an environment
        // that stopped in between must not gain a script session — for chroot that
        // would be an ruri session whose mounts nothing is left to tear down.
        val dispatcher = ManualDispatcher()
        val f = Fixture(dispatcher)
        try {
            f.backend.supportedEnvs += 7
            f.plugins.value = listOf(testPlugin())
            f.environments.value = EnvironmentSnapshot(listOf(testEnv()))

            // restart() reads the fresh env for its instance and queues the start
            // coroutine without running it; flipping the snapshot before pumping
            // lands the stop inside the window the fresh lookup must catch.
            f.manager.restart(testKey())
            f.environments.value = EnvironmentSnapshot(
                listOf(testEnv(status = EnvironmentStatus.Stopped)),
            )
            pumpUntil(dispatcher) {
                f.manager.states.value[testKey()] == PluginServiceState.NotRunning
            }

            assertTrue(f.backend.starts.isEmpty())
        } finally {
            f.shutdown()
        }
    }

    @Test
    fun startServiceRunsAgainstTheFreshEnvironment() = runBlocking {
        assumeShell()
        val dispatcher = ManualDispatcher()
        val f = Fixture(dispatcher)
        try {
            f.backend.supportedEnvs += 7
            f.plugins.value = listOf(testPlugin())
            f.environments.value = EnvironmentSnapshot(listOf(testEnv(storageBytes = 1_000_000_000L)))

            f.manager.restart(testKey())
            f.environments.value = EnvironmentSnapshot(listOf(testEnv(storageBytes = 2_000_000_000L)))
            pumpUntil(dispatcher) {
                f.manager.states.value[testKey()] is PluginServiceState.Running
            }

            assertEquals(2_000_000_000L, f.backend.starts.single().environment.storageBytes)
        } finally {
            f.shutdown()
        }
    }

    @Test
    fun stopServiceRunsAgainstTheFreshEnvironment() = runBlocking {
        assumeShell()
        val f = Fixture()
        try {
            f.backend.supportedEnvs += 7
            f.plugins.value = listOf(testPlugin())
            f.environments.value = EnvironmentSnapshot(listOf(testEnv(storageBytes = 1_000_000_000L)))
            awaitRunning(f, testKey())

            f.environments.value = EnvironmentSnapshot(listOf(testEnv(storageBytes = 2_000_000_000L)))
            f.manager.stopEnvironment(testEnv())

            assertEquals(2_000_000_000L, f.backend.stops.single().environment.storageBytes)
        } finally {
            f.shutdown()
        }
    }

    @Test
    fun snapshotStopEndsTheService() = runBlocking {
        assumeShell()
        val f = Fixture()
        try {
            f.backend.supportedEnvs += 7
            f.plugins.value = listOf(testPlugin())
            f.environments.value = EnvironmentSnapshot(listOf(testEnv()))
            awaitRunning(f, testKey())

            // The environment reads Stopped without an explicit stopEnvironment — the
            // reconcile path ends the service the same way.
            f.environments.value = EnvironmentSnapshot(
                listOf(testEnv(status = EnvironmentStatus.Stopped)),
            )

            awaitState(f, testKey()) { it == PluginServiceState.NotRunning }
            assertEquals(1, f.backend.stops.size)
        } finally {
            f.shutdown()
        }
    }

    @Test
    fun disabledPluginEndsTheService() = runBlocking {
        assumeShell()
        val f = Fixture()
        try {
            f.backend.supportedEnvs += 7
            f.plugins.value = listOf(testPlugin())
            f.environments.value = EnvironmentSnapshot(listOf(testEnv()))
            awaitRunning(f, testKey())

            f.plugins.value = listOf(testPlugin(enabled = false))

            awaitState(f, testKey()) { it == PluginServiceState.NotRunning }
            // A disabled plugin's scripts must not run again — not even service.stop;
            // the process tree is killed outright.
            assertTrue(f.backend.stops.isEmpty())
        } finally {
            f.shutdown()
        }
    }

    @Test
    fun failedStartStaysDownUntilRestart() = runBlocking {
        assumeShell()
        val f = Fixture()
        try {
            f.backend.supportedEnvs += 7
            f.backend.startResult = PluginRuntimeCall.Failed(ScriptFailureKind.Timeout, "no answer")
            f.plugins.value = listOf(testPlugin())
            f.environments.value = EnvironmentSnapshot(listOf(testEnv()))

            val failed = awaitState(f, testKey()) { it is PluginServiceState.Failed }
                as PluginServiceState.Failed
            assertEquals("no answer", failed.error)

            // No automatic retry while the environment keeps running.
            delay(400)
            assertEquals(1, f.backend.starts.size)

            f.backend.startResult = null
            f.manager.restart(testKey())
            awaitRunning(f, testKey())
            assertEquals(2, f.backend.starts.size)
        } finally {
            f.shutdown()
        }
    }

    @Test
    fun cleanSelfExitReadsStopped(): Unit = runBlocking {
        assumeShell()
        val f = Fixture()
        try {
            f.backend.supportedEnvs += 7
            f.backend.startScript = """cat >/dev/null; printf '%s\n' '{"ok":true}'; sleep 0.4; exit 0"""
            f.plugins.value = listOf(testPlugin())
            f.environments.value = EnvironmentSnapshot(listOf(testEnv()))

            awaitRunning(f, testKey())
            awaitState(f, testKey()) { it == PluginServiceState.NotRunning }
        } finally {
            f.shutdown()
        }
    }

    @Test
    fun nonZeroSelfExitReadsFailed() = runBlocking {
        assumeShell()
        val f = Fixture()
        try {
            f.backend.supportedEnvs += 7
            f.backend.startScript = """cat >/dev/null; printf '%s\n' '{"ok":true}'; sleep 0.4; exit 3"""
            f.plugins.value = listOf(testPlugin())
            f.environments.value = EnvironmentSnapshot(listOf(testEnv()))

            awaitRunning(f, testKey())
            val failed = awaitState(f, testKey()) { it is PluginServiceState.Failed }
                as PluginServiceState.Failed
            assertEquals(3, failed.exitCode)
        } finally {
            f.shutdown()
        }
    }

    // endregion

    // region events and open links

    @Test
    fun eventLinesUpdateTheRunningState() = runBlocking {
        assumeShell()
        val f = Fixture()
        try {
            f.backend.supportedEnvs += 7
            f.backend.startScript = """
                cat >/dev/null
                printf '%s\n' '{"status":"booting"}'
                printf '%s\n' '{"ok":true}'
                sleep 0.4
                printf '%s\n' '{"status":"ready"}'
                printf '%s\n' '{"open":"https://example.com/app"}'
                exec sleep 30
            """.trimIndent()
            f.plugins.value = listOf(testPlugin())
            f.environments.value = EnvironmentSnapshot(listOf(testEnv()))

            awaitRunning(f, testKey())

            val opens = Channel<String>(Channel.UNLIMITED)
            val collect = f.scope.async {
                PluginOpens.requests.collect { opens.send(it) }
            }
            delay(150)

            // An event that landed before the response was buffered into Running; the
            // later lines replace status and open.
            val settled = awaitState(f, testKey()) {
                (it as? PluginServiceState.Running)
                    ?.let { r -> r.status == "ready" && r.open != null } == true
            } as PluginServiceState.Running
            assertEquals("ready", settled.status)
            assertEquals("https://example.com/app", settled.open)
            assertEquals("https://example.com/app", withTimeout(5_000) { opens.receive() })
            collect.cancel()
        } finally {
            f.shutdown()
        }
    }

    @Test
    fun refusedOpenSchemesNeverReachTheState() = runBlocking {
        assumeShell()
        val f = Fixture()
        try {
            f.backend.supportedEnvs += 7
            f.backend.startScript = """
                cat >/dev/null
                printf '%s\n' '{"ok":true,"open":"https://example.com/first"}'
                sleep 0.4
                printf '%s\n' '{"open":"file:///sdcard/secret"}'
                printf '%s\n' '{"open":"intent://scan"}'
                printf '%s\n' '{"open":"content://media/1"}'
                exec sleep 30
            """.trimIndent()
            f.plugins.value = listOf(testPlugin())
            f.environments.value = EnvironmentSnapshot(listOf(testEnv()))

            val running = awaitState(f, testKey()) { it is PluginServiceState.Running }
                as PluginServiceState.Running
            // The response's own open survives; the refused event lines change nothing.
            assertEquals("https://example.com/first", running.open)
            delay(800)
            val settled = f.manager.states.value[testKey()] as PluginServiceState.Running
            assertEquals("https://example.com/first", settled.open)
        } finally {
            f.shutdown()
        }
    }

    // endregion

    // region openablePluginUri

    @Test
    fun openablePluginUriKeepsEverySchemeButTheRefusedOnes() {
        assertEquals("https://example.com/x", openablePluginUri("https://example.com/x"))
        assertEquals("vnc://host:5900", openablePluginUri("vnc://host:5900"))
        assertEquals("myapp://open", openablePluginUri("myapp://open"))
        assertEquals("HTTPS://example.com", openablePluginUri("HTTPS://example.com"))
        for (bad in listOf(
            "intent://x", "INTENT://x", "file:///sdcard/x", "FILE://x",
            "content://media/1", "Content://x", "not a uri", "example.com/path",
            "1abc://x", "", "   ",
        )) {
            assertNull("expected null for <$bad>", openablePluginUri(bad))
        }
        assertNull(openablePluginUri(null))
    }

    // endregion

    // region event line parsing

    @Test
    fun streamDecoderReadsTheEventShapesAndTheResponse() {
        val events = mutableListOf<PluginScriptEvent>()
        val decoder = PluginScriptProtocol.StreamDecoder(eventsAfterResponse = true)
        decoder.feed("""{"status":"up"}""") { events += it }
        decoder.feed("""{"open":"https://x"}""") { events += it }
        decoder.feed("""{"progress":0.5}""") { events += it }
        decoder.feed("""{"progress":null}""") { events += it }
        assertEquals(
            listOf(
                PluginScriptEvent.Status("up"),
                PluginScriptEvent.Open("https://x"),
                PluginScriptEvent.Progress(0.5),
                PluginScriptEvent.Progress(null),
            ),
            events,
        )
        assertNull(decoder.response)
        assertNull(decoder.invalid)

        decoder.feed("""{"ok":true,"text":"done"}""")
        assertEquals(true, decoder.response?.ok)
        assertEquals("done", decoder.response?.text)
    }

    @Test
    fun streamDecoderRejectsMalformedOutputAndIgnoresUnknownObjects() {
        for (line in listOf("not json", "[1,2]", """{"ok":"yes"}""")) {
            val decoder = PluginScriptProtocol.StreamDecoder()
            decoder.feed(line)
            assertTrue("expected invalid for <$line>", decoder.invalid != null)
        }
        // Valid JSON that is neither a response nor a known event is ignored, not an error.
        val events = mutableListOf<PluginScriptEvent>()
        val decoder = PluginScriptProtocol.StreamDecoder()
        for (line in listOf(
            """{"other":1}""", """{"progress":"x"}""", """{"progress":1.5}""",
            """{"status":5}""",
        )) {
            decoder.feed(line) { events += it }
        }
        assertTrue(events.isEmpty())
        assertNull(decoder.invalid)
        assertNull(decoder.response)
    }

    // endregion

    // region runPersistent

    @Test
    fun runPersistentAnswersThenStreamsEvents() = runBlocking {
        val events = CopyOnWriteArrayList<PluginScriptEvent>()
        val result = PluginScriptRunner.runPersistent(
            shSpec(
                """
                cat >/dev/null
                printf '%s\n' '{"status":"boot"}'
                printf '%s\n' '{"ok":true,"text":"up"}'
                printf '%s\n' '{"status":"ready"}'
                printf '%s\n' '{"open":"https://example.com"}'
                printf '%s\n' '{"ok":false,"error":"late"}'
                exec sleep 30
                """.trimIndent(),
            ),
            TEST_REQUEST_JSON,
            responseTimeoutMs = 10_000,
            onEvent = { events += it },
        )
        val ready = result as PluginScriptRunner.PersistentScriptResult.Ready
        assertTrue(ready.response.ok)
        assertEquals("up", ready.response.text)
        assertTrue(ready.call.alive)

        // Event delivery rides the reader thread; poll briefly for the last line. The
        // second ok-carrying line is not an event and must not appear.
        val deadline = System.currentTimeMillis() + 5_000
        while (events.size < 3 && System.currentTimeMillis() < deadline) delay(20)
        assertEquals(
            listOf(
                PluginScriptEvent.Status("boot"),
                PluginScriptEvent.Status("ready"),
                PluginScriptEvent.Open("https://example.com"),
            ),
            events.toList(),
        )
        assertNull(ready.call.close())
    }

    @Test
    fun runPersistentFailsWhenTheScriptExitsEarly() = runBlocking {
        val result = PluginScriptRunner.runPersistent(
            shSpec("""cat >/dev/null; echo 'boom' >&2; exit 3"""),
            TEST_REQUEST_JSON,
            responseTimeoutMs = 10_000,
        )
        val failed = result as PluginScriptRunner.PersistentScriptResult.Failed
        assertEquals(ScriptFailureKind.ExitCode, failed.failure.kind)
        assertTrue(failed.failure.stderrTail.contains("boom"))
    }

    @Test
    fun runPersistentAcceptsAnAnswerThenCleanExitForAPageLoad() = runBlocking {
        val result = PluginScriptRunner.runPersistent(
            shSpec("""cat >/dev/null; printf '%s\n' '{"ok":true,"text":"page"}'"""),
            TEST_REQUEST_JSON,
            responseTimeoutMs = 10_000,
            mayExitAfterAnswer = true,
        )
        val ready = result as PluginScriptRunner.PersistentScriptResult.Ready
        assertEquals("page", ready.response.text)
        assertNull(ready.call.close())
    }

    @Test
    fun runPersistentTimesOutWhenNothingAnswers() = runBlocking {
        val result = PluginScriptRunner.runPersistent(
            shSpec("sleep 30"),
            TEST_REQUEST_JSON,
            responseTimeoutMs = 500,
        )
        val failed = result as PluginScriptRunner.PersistentScriptResult.Failed
        assertEquals(ScriptFailureKind.Timeout, failed.failure.kind)
    }

    // endregion
}
