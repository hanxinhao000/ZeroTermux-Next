package dev.zerotermux.terminal.data

import dev.zerotermux.environment.data.TermuxFileBroker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TermuxAmPlanTest {

    private val identity: (List<String>) -> List<String> = { it }

    @Test
    fun fileArgumentIsRewrittenByTheBrokerBeforeTheCommandRuns() {
        val seen = mutableListOf<List<String>>()
        val plan = planAmLine(
            "start -a android.intent.action.VIEW -d /data/data/com.termux/files/home/x.pdf -t application/pdf",
            identity,
        ) { args ->
            seen += args
            // The broker grants the plugin a content URI and adds the lease extra.
            TermuxFileBroker.Forwarded.Ready(
                args.map { if (it.startsWith("/data/data/")) "content://dev.zerotermux.files/grant/1" else it } +
                    listOf("--es", "dev.zerotermux.FILE_LEASE", "tok-1"),
            )
        }
        // The broker sees the raw path first, the command runs with the granted URI.
        assertEquals("/data/data/com.termux/files/home/x.pdf", seen.single()[seen.single().indexOf("-d") + 1])
        val run = plan as AmLinePlan.Run
        assertEquals("content://dev.zerotermux.files/grant/1", run.command.data)
        assertEquals("application/pdf", run.command.mimeType)
        assertEquals(listOf(AmExtra("dev.zerotermux.FILE_LEASE", AmExtraType.STRING, "tok-1")), run.command.extras)
    }

    @Test
    fun componentMappingHappensBeforeTheBrokerSeesTheArguments() {
        val seen = mutableListOf<List<String>>()
        planAmLine("start -n com.termux.api/.Foo", { args -> args.map { it.replace("com.termux.", "dev.zerotermux.") } }) { args ->
            seen += args
            TermuxFileBroker.Forwarded.Ready(args)
        }
        assertEquals(listOf("start", "-n", "dev.zerotermux.api/.Foo"), seen.single())
    }

    @Test
    fun brokerRefusalIsTheReplyWithExitCodeOne() {
        val plan = planAmLine("start -d /data/data/com.termux/files/home/y", identity) {
            TermuxFileBroker.Forwarded.Refused("ERROR: the file is not inside the environment")
        }
        val done = plan as AmLinePlan.Done
        assertEquals(1, done.result.exitCode)
        assertEquals("ERROR: the file is not inside the environment\n", done.result.stdout)
        assertEquals("", done.result.stderr)
    }

    @Test
    fun refusalOutputKeepsItsOwnNewline() {
        val plan = planAmLine("start", identity) { TermuxFileBroker.Forwarded.Refused("ERROR: nope\n") }
        assertEquals("ERROR: nope\n", (plan as AmLinePlan.Done).result.stdout)
    }

    @Test
    fun unterminatedQuoteNeverReachesTheBroker() {
        var called = false
        val plan = planAmLine("start -a \"x", identity) {
            called = true
            TermuxFileBroker.Forwarded.Ready(it)
        }
        assertTrue(plan is AmLinePlan.Done)
        assertTrue(!called)
    }

    @Test
    fun unknownCommandAfterTheBrokerIsRefusedWithItsMessage() {
        val plan = planAmLine("frobnicate", identity) { TermuxFileBroker.Forwarded.Ready(it) }
        assertEquals("Error: Unknown command: frobnicate\n", (plan as AmLinePlan.Done).result.stderr)
    }
}
