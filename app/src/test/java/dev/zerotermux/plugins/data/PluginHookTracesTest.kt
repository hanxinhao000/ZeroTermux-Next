package dev.zerotermux.plugins.data

import dev.zerotermux.plugins.region.RegionId
import dev.zerotermux.plugins.runs.HookChangeTarget
import dev.zerotermux.plugins.runs.HookFailure
import dev.zerotermux.plugins.runs.HookFailureKind
import dev.zerotermux.plugins.runs.HookFieldChange
import dev.zerotermux.plugins.runs.HookFinalStatus
import dev.zerotermux.plugins.runs.HookForm
import dev.zerotermux.plugins.runs.HookOrder
import dev.zerotermux.plugins.runs.HookSkipReason
import dev.zerotermux.plugins.runs.HookSource
import dev.zerotermux.plugins.runs.HookTraceFinal
import dev.zerotermux.plugins.runs.HookTraceLink
import dev.zerotermux.plugins.runs.HookTraceOutcome
import dev.zerotermux.plugins.runs.HookValue
import dev.zerotermux.plugins.runs.PluginHookTrace
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PluginHookTracesTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private lateinit var dir: File
    private lateinit var store: PluginHookTraces

    private val sessionOpen = RegionId.parse("session.open@1")!!
    private val envStart = RegionId.parse("environment.start@1")!!

    @Before
    fun setUp() {
        dir = File(temporaryFolder.root, "hook-traces")
        store = PluginHookTraces(dir) { _, _, _ -> }
    }

    private fun trace(
        invocation: String,
        region: RegionId = sessionOpen,
        startedAt: Long = 1_000,
        links: List<HookTraceLink> = listOf(modifyLink("dev.example.a")),
        final: HookTraceFinal = HookTraceFinal(HookFinalStatus.Completed),
    ) = PluginHookTrace(
        invocation = invocation,
        region = region,
        environmentId = 7,
        sessionId = 12,
        origin = "person",
        startedAt = startedAt,
        durationMs = 40,
        links = links,
        final = final,
    )

    private fun modifyLink(plugin: String) = HookTraceLink(
        plugin = plugin,
        source = HookSource.Schema3,
        form = HookForm.Program,
        order = HookOrder.Normal,
        outcome = HookTraceOutcome.ModifyArgs,
        ownMs = 120,
        changes = listOf(
            HookFieldChange(
                target = HookChangeTarget.Args,
                field = "variables",
                before = HookValue("\"xterm-256color\"", truncated = false),
                after = HookValue("\"/srv/app\"", truncated = false),
            ),
        ),
    )

    @Test
    fun roundTripKeepsEveryFieldOfTheProtocolShape() = runBlocking {
        val links = listOf(
            modifyLink("dev.example.a"),
            HookTraceLink(
                plugin = "dev.example.b",
                source = HookSource.Schema3,
                form = HookForm.Script,
                order = HookOrder.Late,
                outcome = HookTraceOutcome.Skipped,
                skipReason = HookSkipReason.Superseded,
                by = "dev.example.c",
            ),
            HookTraceLink(
                plugin = "dev.example.legacy",
                source = HookSource.Schema2,
                form = HookForm.Hook,
                order = null,
                outcome = HookTraceOutcome.Failed,
                ownMs = 310,
                failure = HookFailure(HookFailureKind.Crash, "exit 139"),
            ),
        )
        val final = HookTraceFinal(HookFinalStatus.Cancelled, by = "dev.example.a", reason = "not now")
        val written = trace("inv-1", links = links, final = final)

        store.record(written).join()

        assertEquals(listOf(written), store.listByRegion(sessionOpen))
    }

    @Test
    fun replacedAndFailedFinalsRoundTrip() = runBlocking {
        val replaced = trace("inv-r", final = HookTraceFinal(HookFinalStatus.Replaced, by = "dev.example.a"))
        val failed = trace(
            "inv-f",
            final = HookTraceFinal(HookFinalStatus.Failed, failureKind = HookFailureKind.InvalidOutput),
        )

        store.record(replaced).join()
        store.record(failed).join()

        assertEquals(listOf(failed, replaced), store.listByRegion(sessionOpen))
    }

    @Test
    fun listByRegionIsNewestFirstAndOnlyThatRegion() = runBlocking {
        store.record(trace("inv-old", startedAt = 1_000)).join()
        store.record(trace("inv-new", startedAt = 2_000)).join()
        store.record(trace("inv-other", region = envStart, startedAt = 3_000)).join()

        val listed = store.listByRegion(sessionOpen)

        assertEquals(listOf("inv-new", "inv-old"), listed.map { it.invocation })
        assertEquals(listOf("inv-other"), store.listByRegion(envStart).map { it.invocation })
    }

    @Test
    fun listByPluginFindsTheCallsItTookPartIn() = runBlocking {
        store.record(trace("inv-1", startedAt = 1_000, links = listOf(modifyLink("dev.example.a")))).join()
        store.record(trace("inv-2", startedAt = 2_000, links = listOf(modifyLink("dev.example.b")))).join()
        store.record(trace("inv-3", region = envStart, startedAt = 3_000, links = listOf(modifyLink("dev.example.a")))).join()

        val listed = store.listByPlugin("dev.example.a")

        assertEquals(listOf("inv-3", "inv-1"), listed.map { it.invocation })
        assertTrue(store.listByPlugin("dev.example.unknown").isEmpty())
    }

    @Test
    fun capKeepsEachPluginsNewestTracesPerRegion() = runBlocking {
        val cap = PluginHookTraces.MAX_PER_PLUGIN
        for (index in 1..cap + 5) {
            store.record(trace("inv-$index", startedAt = index.toLong())).join()
        }

        val listed = store.listByRegion(sessionOpen)

        assertEquals(cap, listed.size)
        assertEquals("inv-${cap + 5}", listed.first().invocation)
        assertEquals("inv-6", listed.last().invocation)
    }

    @Test
    fun aBusyPluginDoesNotPushAnotherPluginsTracesOut() = runBlocking {
        val cap = PluginHookTraces.MAX_PER_PLUGIN
        store.record(trace("inv-quiet", startedAt = 1, links = listOf(modifyLink("dev.example.quiet")))).join()
        for (index in 1..cap + 5) {
            store.record(
                trace("inv-busy-$index", startedAt = 100L + index, links = listOf(modifyLink("dev.example.busy"))),
            ).join()
        }

        assertEquals(listOf("inv-quiet"), store.listByPlugin("dev.example.quiet").map { it.invocation })
        assertEquals(cap, store.listByPlugin("dev.example.busy").size)
    }

    @Test
    fun aTraceStaysWhileAnyPluginInItsChainStillCountsIt() = runBlocking {
        val cap = PluginHookTraces.MAX_PER_PLUGIN
        val both = listOf(modifyLink("dev.example.a"), modifyLink("dev.example.b"))
        store.record(trace("inv-shared", startedAt = 1, links = both)).join()
        for (index in 1..cap) {
            store.record(trace("inv-a-$index", startedAt = 100L + index, links = listOf(modifyLink("dev.example.a")))).join()
        }

        // The shared trace is past a's newest 100 but b still counts it, so it stays for both.
        assertEquals("inv-shared", store.listByPlugin("dev.example.a").last().invocation)
        assertEquals(cap + 1, store.listByPlugin("dev.example.a").size)
        assertEquals(listOf("inv-shared"), store.listByPlugin("dev.example.b").map { it.invocation })
    }

    @Test
    fun cutValuesAreFlaggedAndReadBackAsText() = runBlocking {
        val big = "\"" + "x".repeat(HookValue.MAX_CHARS + 100) + "\""
        val bounded = HookValue.bounded(big)
        assertTrue(bounded.truncated)
        assertEquals(HookValue.MAX_CHARS, bounded.json.length)

        val link = HookTraceLink(
            plugin = "dev.example.a",
            source = HookSource.Schema3,
            form = HookForm.Program,
            order = HookOrder.Normal,
            outcome = HookTraceOutcome.ModifyResult,
            changes = listOf(
                HookFieldChange(
                    target = HookChangeTarget.Result,
                    field = "output",
                    before = HookValue("\"plain\"", truncated = false),
                    after = bounded,
                ),
            ),
        )
        store.record(trace("inv-big", links = listOf(link))).join()

        val change = store.listByRegion(sessionOpen).single().links.single().changes.single()
        assertEquals(HookValue("\"plain\"", truncated = false), change.before)
        assertEquals(bounded, change.after)
    }

    @Test
    fun missingRegionListsEmpty() = runBlocking {
        assertTrue(store.listByRegion(envStart).isEmpty())
        assertTrue(store.listByPlugin("dev.example.a").isEmpty())
    }

    @Test
    fun linesWithUnknownWordsAreSkipped() = runBlocking {
        store.record(trace("inv-known")).join()
        val file = File(dir, "session.open@1.jsonl")
        file.appendText(
            """{"v":1,"invocation":"inv-future","region":"session.open@1","environmentId":7,""" +
                """"origin":"person","startedAt":5,"durationMs":1,"links":[],"final":{"status":"paused-by-moon"}}""" +
                "\n",
        )

        val listed = store.listByRegion(sessionOpen)

        assertEquals(listOf("inv-known"), listed.map { it.invocation })
    }
}
