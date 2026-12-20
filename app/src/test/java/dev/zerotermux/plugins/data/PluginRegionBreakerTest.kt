package dev.zerotermux.plugins.data

import dev.zerotermux.plugins.region.RegionId
import dev.zerotermux.plugins.region.SuspensionCause
import dev.zerotermux.plugins.runs.HookSkipReason
import dev.zerotermux.plugins.runs.HookTraceOutcome
import dev.zerotermux.plugins.runs.PluginHookTrace
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PluginRegionBreakerTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val open = RegionId.parse("session.open@1")!!
    private val start = RegionId.parse("environment.start@1")!!
    private val plugin = "dev.example.a"
    private val failed = HookTraceOutcome.Failed
    private val timeout = HookTraceOutcome.Timeout
    private val fine = HookTraceOutcome.Observe

    private var now = 1_000_000L
    private val written = ArrayList<PluginHookTrace>()
    private lateinit var file: File

    @Before
    fun setUp() {
        file = File(temporaryFolder.root, "suspensions.json")
    }

    private fun breaker(path: File? = file) = PluginRegionBreaker(path, { now }, { written += it }) { _, _ -> }

    private fun PluginRegionBreaker.observe(vararg outcomes: HookTraceOutcome, id: String = plugin, region: RegionId = open) =
        outcomes.forEach { observe(id, region, it) }

    @Test
    fun threeConsecutiveFailuresSuspend() {
        val breaker = breaker()
        breaker.observe(failed, timeout)
        assertFalse(breaker.isSuspended(plugin, open))
        breaker.observe(failed)
        assertTrue(breaker.isSuspended(plugin, open))
        assertEquals(SuspensionCause.Failure, breaker.suspensionsOf(plugin).single().cause)
    }

    @Test
    fun theCauseIsWhatMostOfTheRunWas() {
        val breaker = breaker()
        // Two errors and a timeout: named for the errors, not for the call that happened to be last.
        breaker.observe(failed, failed, timeout)
        assertEquals(SuspensionCause.Failure, breaker.suspensionsOf(plugin).single().cause)
        val other = breaker()
        other.observe(timeout, timeout, failed, id = "dev.example.b")
        assertEquals(SuspensionCause.Timeout, other.suspensionsOf("dev.example.b").single().cause)
    }

    @Test
    fun aLevelRunIsNamedForTheLatestKind() {
        val breaker = breaker()
        // Five in the window with no three in a row: three errors, two timeouts.
        breaker.observe(failed, timeout, fine, failed, timeout, fine, failed)
        assertEquals(SuspensionCause.Failure, breaker.suspensionsOf(plugin).single().cause)
        val other = breaker()
        other.observe(failed, timeout, fine, failed, timeout, fine, timeout, id = "dev.example.b")
        assertEquals(SuspensionCause.Timeout, other.suspensionsOf("dev.example.b").single().cause)
    }

    @Test
    fun anErrorTheScriptThrewIsNeverCalledATimeout() {
        val breaker = breaker()
        breaker.observe(failed, failed, failed)
        assertEquals(SuspensionCause.Failure, breaker.suspensionsOf(plugin).single().cause)
    }

    @Test
    fun crashesAreCountedAndNamedApart() {
        val breaker = breaker()
        repeat(3) { breaker.observe(plugin, open, failed, crashed = true) }
        assertEquals(SuspensionCause.Crash, breaker.suspensionsOf(plugin).single().cause)
        assertEquals("breaker-crash", written.last().final.reason)
        // The cause survives a restart.
        assertEquals(SuspensionCause.Crash, breaker().suspensionOf(plugin, open)?.cause)
    }

    @Test
    fun aCrashAmongErrorsDoesNotRenameThem() {
        val breaker = breaker()
        breaker.observe(plugin, open, failed, crashed = true)
        breaker.observe(failed, failed)
        assertEquals(SuspensionCause.Failure, breaker.suspensionsOf(plugin).single().cause)
    }

    @Test
    fun anAnswerEndsTheRunButNotTheWindow() {
        val breaker = breaker()
        breaker.observe(failed, failed, fine, failed, failed)
        assertFalse(breaker.isSuspended(plugin, open))
        // The fifth failure inside ten minutes trips it though no three were in a row.
        now += 1_000
        breaker.observe(fine, failed)
        assertTrue(breaker.isSuspended(plugin, open))
    }

    @Test
    fun failuresOlderThanTheWindowDoNotCount() {
        val breaker = breaker()
        breaker.observe(failed, failed, fine)
        now += PluginRegionBreaker.WINDOW_MS
        breaker.observe(failed, failed, fine, failed, fine)
        assertFalse(breaker.isSuspended(plugin, open))
        now += PluginRegionBreaker.WINDOW_MS - 1
        breaker.observe(failed, fine)
        // Two inside the window since the last, not five.
        assertFalse(breaker.isSuspended(plugin, open))
    }

    @Test
    fun skippedLinksAreNotCounted() {
        val breaker = breaker()
        breaker.observe(failed, failed, HookTraceOutcome.Skipped, HookTraceOutcome.Skipped)
        assertFalse(breaker.isSuspended(plugin, open))
        breaker.observe(failed)
        assertTrue(breaker.isSuspended(plugin, open))
    }

    @Test
    fun onlyThatPluginInThatRegionIsHeldBack() {
        val breaker = breaker()
        breaker.observe(failed, failed, failed)
        assertFalse(breaker.isSuspended(plugin, start))
        assertFalse(breaker.isSuspended("dev.example.b", open))
        breaker.observe(failed, failed, id = "dev.example.b")
        breaker.observe(failed, failed, region = start)
        assertEquals(1, breaker.suspensions.value.size)
    }

    @Test
    fun theOverviewPauseHoldsOneRegionUntilResumed() {
        val breaker = breaker()
        assertTrue(breaker.pause(plugin, open))
        assertFalse(breaker.pause(plugin, open))
        assertFalse(breaker.isSuspended(plugin, start))
        assertEquals(SuspensionCause.Person, breaker.suspensionOf(plugin, open)?.cause)
        assertEquals(HookSkipReason.PersonPaused, written.last().links.single().skipReason)
        // A restart keeps it, and failures do not count while it holds.
        assertTrue(breaker().isSuspended(plugin, open))
        breaker.observe(failed, failed, failed)
        assertEquals(SuspensionCause.Person, breaker.suspensionOf(plugin, open)?.cause)
        assertTrue(breaker.resume(plugin, open))
        assertFalse(breaker.isSuspended(plugin, open))
    }

    @Test
    fun resumeLiftsItAndCountsAfresh() {
        val breaker = breaker()
        breaker.observe(failed, failed, failed)
        assertTrue(breaker.resume(plugin, open))
        assertFalse(breaker.resume(plugin, open))
        assertFalse(breaker.isSuspended(plugin, open))
        assertTrue(breaker.suspensions.value.isEmpty())
        breaker.observe(failed, failed)
        assertFalse(breaker.isSuspended(plugin, open))
        breaker.observe(failed)
        assertTrue(breaker.isSuspended(plugin, open))
    }

    @Test
    fun suspensionsSurviveARestartAndResumeIsPersisted() {
        val first = breaker()
        first.observe(timeout, timeout, timeout)
        val since = first.suspensionsOf(plugin).single().since
        val second = breaker()
        assertEquals(listOf(first.suspensions.value.single()), second.suspensions.value)
        assertEquals(since, second.suspensionsOf(plugin).single().since)
        assertTrue(second.isSuspended(plugin, open))
        second.resume(plugin, open)
        assertTrue(breaker().suspensions.value.isEmpty())
    }

    @Test
    fun anUnreadableFileLoadsAsNothingSuspended() {
        file.writeText("not json")
        assertTrue(breaker().suspensions.value.isEmpty())
    }

    @Test
    fun uninstalledPluginsAreForgotten() {
        val breaker = breaker()
        breaker.observe(failed, failed, failed)
        breaker.observe(failed, failed, id = "dev.example.b")
        breaker.forget(plugin)
        assertTrue(breaker.suspensions.value.isEmpty())
        // Its counts went with it: a reinstall starts clean, while an installed plugin keeps its own.
        breaker.observe(failed, id = plugin)
        assertFalse(breaker.isSuspended(plugin, open))
        breaker.observe(failed, id = "dev.example.b")
        assertTrue(breaker.isSuspended("dev.example.b", open))
    }

    @Test
    fun suspendingAndResumingAreTraced() = runBlocking {
        val breaker = breaker()
        breaker.observe(failed, failed, failed)
        breaker.resume(plugin, open)
        val (paused, resumed) = written
        assertEquals(open, paused.region)
        assertEquals("host", paused.origin)
        val link = paused.links.single()
        assertEquals(plugin, link.plugin)
        assertEquals(HookTraceOutcome.Skipped, link.outcome)
        assertEquals(HookSkipReason.Suspended, link.skipReason)
        assertEquals("breaker-failure", paused.final.reason)
        assertEquals(HookTraceOutcome.Observe, resumed.links.single().outcome)
        assertEquals("breaker-resumed", resumed.final.reason)

        // The traces survive the real store's encoding.
        val store = PluginHookTraces(File(temporaryFolder.root, "traces")) { _, _, _ -> }
        written.forEach { store.record(it) }
        store.awaitIdle()
        assertEquals(2, store.listByRegion(open).size)
    }
}
