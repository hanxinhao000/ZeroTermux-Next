package dev.zerotermux.terminal

import dev.zerotermux.plugins.region.RegionCallOrigin
import dev.zerotermux.plugins.region.SessionStreamDirection
import dev.zerotermux.plugins.region.StreamBudgets
import dev.zerotermux.plugins.region.StreamRewrite
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The terminal's side of the stream links: the shared input queue and the output pipe. */
class SessionStreamsTest {

    private class Links(
        override val budgets: StreamBudgets = StreamBudgets(),
        var linkedNow: Boolean = true,
        val answer: suspend (SessionStreamDirection, ByteArray, RegionCallOrigin) -> StreamRewrite =
            { _, bytes, _ -> StreamRewrite.Bytes(bytes) },
    ) : SessionStreamLinks {
        val seen = CopyOnWriteArrayList<String>()
        val behind = CopyOnWriteArrayList<SessionStreamDirection>()

        override fun linked(direction: SessionStreamDirection) = linkedNow && direction !in behind

        override suspend fun rewrite(direction: SessionStreamDirection, bytes: ByteArray, origin: RegionCallOrigin): StreamRewrite {
            seen += "${origin.wireName}:${bytes.decodeToString()}"
            return answer(direction, bytes, origin)
        }

        override fun fellBehind(direction: SessionStreamDirection) {
            behind += direction
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private fun awaitUntil(condition: () -> Boolean) = runBlocking {
        withTimeout(5_000) { while (!condition()) delay(2) }
    }

    @Test
    fun `input from the app and the web page share one ordered queue`() {
        val gate = CompletableDeferred<Unit>()
        val links = Links(answer = { _, bytes, _ ->
            if (bytes.decodeToString() == "a") gate.await()
            StreamRewrite.Bytes(bytes.decodeToString().uppercase().toByteArray())
        })
        val streams = SessionStreams(links, scope)
        val written = CopyOnWriteArrayList<String>()
        assertTrue(streams.interceptsInput())
        streams.submitInput("a".toByteArray(), RegionCallOrigin.Person) { written += it.decodeToString() }
        awaitUntil { links.seen.size == 1 }
        streams.submitInput("b".toByteArray(), RegionCallOrigin.Remote) { written += "remote " + it.decodeToString() }
        // While a chunk waits, even with no link left, later input queues behind it.
        links.linkedNow = false
        assertTrue(streams.interceptsInput())
        gate.complete(Unit)
        awaitUntil { written.size == 2 }
        assertEquals(listOf("A", "remote b"), written)
        assertEquals(listOf("person:a"), links.seen)
        awaitUntil { !streams.interceptsInput() }
        streams.close()
    }

    @Test
    fun `a dropped chunk never reaches the session`() {
        val links = Links(answer = { _, bytes, _ ->
            if (bytes.decodeToString() == "x") StreamRewrite.Cancelled("p") else StreamRewrite.Bytes(bytes)
        })
        val streams = SessionStreams(links, scope)
        val written = CopyOnWriteArrayList<String>()
        for (key in listOf("x", "y")) streams.submitInput(key.toByteArray(), RegionCallOrigin.Person) { written += it.decodeToString() }
        awaitUntil { written.isNotEmpty() }
        assertEquals(listOf("y"), written)
        assertEquals(listOf("person:x", "person:y"), links.seen)
        streams.close()
    }

    @Test
    fun `input past the queue cap bypasses the links`() {
        val stuck = CompletableDeferred<Unit>()
        val links = Links(budgets = StreamBudgets(inputQueueBytes = 4), answer = { _, bytes, _ ->
            stuck.await()
            StreamRewrite.Bytes(bytes)
        })
        val streams = SessionStreams(links, scope)
        val written = CopyOnWriteArrayList<String>()
        streams.submitInput("abc".toByteArray(), RegionCallOrigin.Person) { written += it.decodeToString() }
        awaitUntil { links.seen.size == 1 }
        streams.submitInput("de".toByteArray(), RegionCallOrigin.Person) { written += it.decodeToString() }
        assertEquals(listOf(SessionStreamDirection.Input), links.behind)
        stuck.complete(Unit)
        awaitUntil { written.size == 2 }
        // The second chunk went through unchanged without meeting a link.
        assertEquals(listOf("person:abc"), links.seen)
        assertEquals(listOf("abc", "de"), written)
        streams.close()
    }

    @Test
    fun `output pieces end on clean boundaries and a cut tail waits for the rest`() {
        val links = Links(budgets = StreamBudgets(tailWaitMs = 2_000))
        val shown = CopyOnWriteArrayList<String>()
        val pipe = OutputRewritePipe(links, scope) { shown += it.decodeToString() }
        val euro = "€".toByteArray()
        // "a€" cut inside the euro sign, then an escape sequence cut after ESC [.
        pipe.offer(byteArrayOf('a'.code.toByte(), euro[0]))
        awaitUntil { shown.size == 1 }
        assertEquals(listOf("a"), shown)
        assertTrue(pipe.busy)
        pipe.offer(byteArrayOf(euro[1], euro[2], 0x1b, '['.code.toByte()))
        awaitUntil { shown.size == 2 }
        pipe.offer("1mX".toByteArray())
        awaitUntil { shown.size == 3 }
        assertEquals(listOf("a", "€", "\u001b[1mX"), shown)
        assertEquals(listOf("system:a", "system:€", "system:\u001b[1mX"), links.seen)
        awaitUntil { !pipe.busy }
        pipe.close()
    }

    @Test
    fun `a cut tail goes as it is once the wait runs out`() {
        val links = Links(budgets = StreamBudgets(tailWaitMs = 10))
        val shown = CopyOnWriteArrayList<String>()
        val pipe = OutputRewritePipe(links, scope) { shown += it.decodeToString(throwOnInvalidSequence = false) }
        pipe.offer(byteArrayOf(0x1b, ']'.code.toByte(), '0'.code.toByte()))
        awaitUntil { shown.size == 1 }
        assertEquals("\u001b]0", shown.single())
        pipe.close()
    }

    @Test
    fun `rewritten output replaces the piece and output past the cap flows unchanged`() {
        val stuck = CompletableDeferred<Unit>()
        val links = Links(budgets = StreamBudgets(outputQueueBytes = 8), answer = { _, bytes, _ ->
            stuck.await()
            StreamRewrite.Bytes("<${bytes.decodeToString()}>".toByteArray())
        })
        val shown = CopyOnWriteArrayList<String>()
        val pipe = OutputRewritePipe(links, scope) { shown += it.decodeToString() }
        pipe.offer("one".toByteArray())
        awaitUntil { links.seen.size == 1 }
        pipe.offer("twothree!".toByteArray())
        assertEquals(listOf(SessionStreamDirection.Output), links.behind)
        stuck.complete(Unit)
        awaitUntil { shown.size == 2 }
        assertEquals(listOf("<one>", "twothree!"), shown)
        assertFalse(links.linked(SessionStreamDirection.Output))
        pipe.close()
        scope.cancel()
    }
}
