package dev.zerotermux.plugins.data.rpc

import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

/** Where a session writes its lines; one call carries one whole line including its newline. */
internal fun interface RpcTransport {
    /** Writes [bytes] and flushes; throws [IOException] once the peer is gone. */
    fun write(bytes: ByteArray)
}

/** How one outgoing request ended. */
internal sealed interface RpcResult {
    data class Ok(val result: Any?) : RpcResult
    data class Error(val error: RpcError) : RpcResult

    /** No answer within the deadline; the peer was told to cancel and a late answer is ignored. */
    data object TimedOut : RpcResult

    /** The session ended before an answer came. */
    data object Closed : RpcResult
}

/** The answer to a request the peer sent. */
internal sealed interface RpcReply {
    data class Ok(val result: Any?) : RpcReply
    data class Err(val error: RpcError) : RpcReply
}

/** Who answers the peer's requests and receives its notifications. */
internal interface RpcHandler {
    suspend fun onRequest(method: String, params: JSONObject): RpcReply

    /** Called in line order on the reading thread; must not block. */
    fun onNotification(method: String, params: JSONObject)
}

/** What a session reports to its owner; every callback may arrive on any thread. */
internal interface RpcSessionEvents {
    /** A line that was not a valid message; [detail] is for logs. */
    fun onViolation(detail: String) {}

    /** An outgoing request hit its deadline. */
    fun onRequestTimedOut(method: String) {}

    /** The peer answered an outgoing request in time. */
    fun onAnswered() {}

    /** Requests in flight in either direction changed to [count]. */
    fun onBusyChanged(count: Int) {}
}

/**
 * One JSON-RPC 2.0 conversation over lines: pairs responses with the requests we sent,
 * answers the peer's requests on [scope], and honors `$/cancel` both ways. It knows
 * nothing about processes or methods: bytes come in through [accept], lines go out through
 * the [RpcTransport], and what the methods mean is the [RpcHandler]'s business.
 */
internal class RpcSession(
    private val transport: RpcTransport,
    private val scope: CoroutineScope,
    private val handler: RpcHandler,
    private val events: RpcSessionEvents = object : RpcSessionEvents {},
    maxLineBytes: Int = RPC_MAX_LINE_BYTES,
    /** Requests from the peer answered at once; more get the Busy error. */
    private val maxIncoming: Int = DEFAULT_MAX_INCOMING,
) {
    private val nextId = AtomicLong(1)
    private val pending = ConcurrentHashMap<Long, CompletableDeferred<RpcResult>>()
    private val incoming = ConcurrentHashMap<Any, Job>()
    private val writeLock = Any()

    @Volatile
    private var closed = false

    private val reader = RpcLineReader(
        maxLineBytes = maxLineBytes,
        onLine = ::onLine,
        onViolation = { events.onViolation("line rejected: $it") },
    )

    val isClosed: Boolean get() = closed

    /** Requests in flight in either direction. */
    val busyCount: Int get() = pending.size + incoming.size

    /** Feeds bytes read from the peer's output. */
    fun accept(chunk: ByteArray, offset: Int, length: Int) {
        if (!closed) reader.accept(chunk, offset, length)
    }

    /** The peer's output ended: a last unterminated line is still read, then the session closes. */
    fun inputEnded() {
        if (!closed) reader.finish()
        close()
    }

    /** Sends a request and waits; [timeoutMs] null waits until the answer or [close]. */
    suspend fun request(method: String, params: JSONObject = JSONObject(), timeoutMs: Long? = null): RpcResult {
        if (closed) return RpcResult.Closed
        val id = nextId.getAndIncrement()
        val answer = CompletableDeferred<RpcResult>()
        pending[id] = answer
        busyChanged()
        try {
            if (closed || !send(RpcMessage.Request(id, method, params))) return RpcResult.Closed
            if (timeoutMs == null) return answer.await()
            return withTimeoutOrNull(timeoutMs) { answer.await() } ?: run {
                send(cancelOf(id))
                events.onRequestTimedOut(method)
                RpcResult.TimedOut
            }
        } catch (e: CancellationException) {
            // The caller gave up: tell the peer so it can stop working on it.
            if (!closed) send(cancelOf(id))
            throw e
        } finally {
            pending.remove(id)
            busyChanged()
        }
    }

    /** Sends a notification; false when the session is closed. */
    fun notify(method: String, params: JSONObject = JSONObject()): Boolean =
        !closed && send(RpcMessage.Notification(method, params))

    /** Ends the session: waiting requests get [RpcResult.Closed], running handlers are cancelled. */
    fun close() {
        if (closed) return
        closed = true
        pending.values.forEach { it.complete(RpcResult.Closed) }
        incoming.values.forEach { it.cancel() }
    }

    private fun cancelOf(id: Any) = RpcMessage.Notification("\$/cancel", JSONObject().put("id", id))

    private fun send(message: RpcMessage): Boolean {
        val bytes = (RpcCodec.encode(message) + "\n").toByteArray(Charsets.UTF_8)
        synchronized(writeLock) {
            if (closed && message !is RpcMessage.Failure) return false
            try {
                transport.write(bytes)
                return true
            } catch (e: IOException) {
                // The peer's input is gone; nothing more can be said to it.
                close()
                return false
            }
        }
    }

    private fun onLine(line: String) {
        when (val decoded = RpcCodec.decode(line)) {
            is RpcDecoded.Invalid -> {
                events.onViolation(decoded.detail)
                send(RpcMessage.Failure(decoded.id, RpcError(decoded.code, decoded.detail)))
            }
            is RpcDecoded.Message -> when (val message = decoded.message) {
                is RpcMessage.Request -> onRequest(message)
                is RpcMessage.Notification -> onNotification(message)
                is RpcMessage.Success -> answer(message.id, RpcResult.Ok(message.result))
                is RpcMessage.Failure -> message.id?.let { answer(it, RpcResult.Error(message.error)) }
            }
        }
    }

    private fun answer(id: Any, result: RpcResult) {
        val waiting = (id as? Long)?.let { pending[it] } ?: return
        if (waiting.complete(result) && result is RpcResult.Ok) events.onAnswered()
    }

    private fun onNotification(message: RpcMessage.Notification) {
        if (message.method == "\$/cancel") {
            val target = message.params.opt("id")
            val key: Any? = when (target) {
                is Int -> target.toLong()
                is Long, is String -> target
                else -> null
            }
            key?.let { incoming[it]?.cancel() }
            return
        }
        handler.onNotification(message.method, message.params)
    }

    private fun onRequest(request: RpcMessage.Request) {
        if (incoming.size >= maxIncoming) {
            send(RpcMessage.Failure(request.id, RpcError(RpcCodes.BUSY, "too many requests in flight")))
            return
        }
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val reply = try {
                    handler.onRequest(request.method, request.params)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: RuntimeException) {
                    RpcReply.Err(RpcError(RpcCodes.INTERNAL_ERROR, "host failed: ${e.javaClass.simpleName}"))
                }
                send(
                    when (reply) {
                        is RpcReply.Ok -> RpcMessage.Success(request.id, reply.result)
                        is RpcReply.Err -> RpcMessage.Failure(request.id, reply.error)
                    },
                )
            } catch (e: CancellationException) {
                if (!closed) {
                    send(RpcMessage.Failure(request.id, RpcError(RpcCodes.REQUEST_CANCELLED, "cancelled")))
                }
                throw e
            } finally {
                incoming.remove(request.id)
                busyChanged()
            }
        }
        if (incoming.putIfAbsent(request.id, job) != null) {
            job.cancel()
            send(RpcMessage.Failure(request.id, RpcError(RpcCodes.INVALID_REQUEST, "duplicate request id")))
            return
        }
        busyChanged()
        job.start()
    }

    private fun busyChanged() = events.onBusyChanged(busyCount)

    companion object {
        const val DEFAULT_MAX_INCOMING = 16
    }
}
