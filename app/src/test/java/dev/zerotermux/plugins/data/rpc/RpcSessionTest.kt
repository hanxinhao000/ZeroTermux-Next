package dev.zerotermux.plugins.data.rpc

import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RpcSessionTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val sent = CopyOnWriteArrayList<RpcMessage>()
    private var broken = false
    private val timeouts = AtomicInteger()
    private val violations = AtomicInteger()

    private val transport = RpcTransport { bytes ->
        if (broken) throw IOException("closed")
        sent += (RpcCodec.decode(String(bytes).trimEnd('\n')) as RpcDecoded.Message).message
    }

    private val events = object : RpcSessionEvents {
        override fun onRequestTimedOut(method: String) { timeouts.incrementAndGet() }
        override fun onViolation(detail: String) { violations.incrementAndGet() }
    }

    @After
    fun tearDown() = scope.coroutineContext[kotlinx.coroutines.Job]!!.cancel()

    private fun session(handler: RpcHandler = object : RpcHandler {
        override suspend fun onRequest(method: String, params: JSONObject) = RpcReply.Ok(JSONObject().put("m", method))
        override fun onNotification(method: String, params: JSONObject) {}
    }, max: Int = 16) = RpcSession(transport, scope, handler, events, maxIncoming = max)

    private fun RpcSession.feed(line: String) = (line + "\n").toByteArray().let { accept(it, 0, it.size) }

    private fun waitFor(what: String, check: () -> Boolean) = runBlocking {
        withTimeout(3000) { while (!check()) delay(5) }
    }

    @Test
    fun `a response completes the request with the same id`() = runBlocking {
        val s = session()
        val result = async { s.request("shutdown", JSONObject(), 2000) }
        waitFor("sent") { sent.isNotEmpty() }
        val request = sent[0] as RpcMessage.Request
        assertEquals(1L, request.id)
        s.feed("""{"jsonrpc":"2.0","id":1,"result":{"ok":true}}""")
        assertTrue((result.await() as RpcResult.Ok).result is JSONObject)
    }

    @Test
    fun `a timeout sends cancel, reports it, and ignores the late answer`() = runBlocking {
        val s = session()
        assertEquals(RpcResult.TimedOut, s.request("slow", JSONObject(), 50))
        val cancel = sent[1] as RpcMessage.Notification
        assertEquals("\$/cancel", cancel.method)
        assertEquals(1L, (cancel.params.get("id") as Number).toLong())
        assertEquals(1, timeouts.get())
        s.feed("""{"jsonrpc":"2.0","id":1,"result":{}}""")
        assertEquals(0, s.busyCount)
    }

    @Test
    fun `an error response surfaces its code`() = runBlocking {
        val s = session()
        val result = async { s.request("x", JSONObject(), 2000) }
        waitFor("sent") { sent.isNotEmpty() }
        s.feed("""{"jsonrpc":"2.0","id":1,"error":{"code":-32050,"message":"failed"}}""")
        assertEquals(-32050, (result.await() as RpcResult.Error).error.code)
    }

    @Test
    fun `peer requests are answered and unknown notifications ignored`() {
        val s = session()
        s.feed("""{"jsonrpc":"2.0","id":"q","method":"environment/get","params":{}}""")
        waitFor("reply") { sent.isNotEmpty() }
        val reply = sent[0] as RpcMessage.Success
        assertEquals("q", reply.id)
    }

    @Test
    fun `peer cancel stops the handler and answers with the cancelled error`() {
        val started = CompletableDeferred<Unit>()
        val s = session(object : RpcHandler {
            override suspend fun onRequest(method: String, params: JSONObject): RpcReply {
                started.complete(Unit)
                awaitCancellation()
            }
            override fun onNotification(method: String, params: JSONObject) {}
        })
        s.feed("""{"jsonrpc":"2.0","id":5,"method":"slow"}""")
        runBlocking { withTimeout(2000) { started.await() } }
        s.feed("""{"jsonrpc":"2.0","method":"${'$'}/cancel","params":{"id":5}}""")
        waitFor("cancelled") { sent.isNotEmpty() }
        assertEquals(RpcCodes.REQUEST_CANCELLED, (sent[0] as RpcMessage.Failure).error.code)
    }

    @Test
    fun `requests beyond the in-flight limit get the busy error`() {
        val gate = CompletableDeferred<Unit>()
        val s = session(object : RpcHandler {
            override suspend fun onRequest(method: String, params: JSONObject): RpcReply {
                gate.await()
                return RpcReply.Ok(null)
            }
            override fun onNotification(method: String, params: JSONObject) {}
        }, max = 2)
        for (id in 1..3) s.feed("""{"jsonrpc":"2.0","id":$id,"method":"m"}""")
        waitFor("busy") { sent.any { it is RpcMessage.Failure } }
        val failure = sent.filterIsInstance<RpcMessage.Failure>().single()
        assertEquals(RpcCodes.BUSY, failure.error.code)
        assertEquals(3L, failure.id)
        gate.complete(Unit)
    }

    @Test
    fun `garbage lines are answered with an error and counted`() {
        val s = session()
        s.feed("this is not json")
        s.feed("""{"jsonrpc":"2.0","id":8,"method":"m","params":3}""")
        waitFor("errors") { sent.size >= 2 }
        assertEquals(2, violations.get())
        val codes = sent.filterIsInstance<RpcMessage.Failure>().map { it.error.code }
        assertEquals(listOf(RpcCodes.PARSE_ERROR, RpcCodes.INVALID_PARAMS), codes)
    }

    @Test
    fun `closing completes waiting requests and a broken pipe closes the session`() = runBlocking {
        val s = session()
        val waiting = async { s.request("x", JSONObject(), null) }
        waitFor("sent") { sent.isNotEmpty() }
        s.close()
        assertEquals(RpcResult.Closed, waiting.await())
        val t = session()
        broken = true
        assertEquals(RpcResult.Closed, t.request("y", JSONObject(), 100))
        assertTrue(t.isClosed)
    }
}
