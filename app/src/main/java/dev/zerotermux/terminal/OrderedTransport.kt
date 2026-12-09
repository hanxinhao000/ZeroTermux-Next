package dev.zerotermux.terminal

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/**
 * A [TerminalTransport] that serializes input writes. Every [write] and [offer] joins one
 * queue that a single coroutine drains into [delegate], so the bytes reach the session in
 * submission order however the callers interleave — typed input, pasted text, paging keys
 * and the AI's commands all share this one path and none can overtake another. Without it,
 * each caller's own coroutine raced the transport directly and a channel that suspends
 * (an SSH shell waiting for its window) let later bytes land first.
 *
 * The queue itself is unbounded: input is a trickle compared to what a terminal consumes,
 * and a stalled transport already bounds the agent's writes with its own timeout. Reads,
 * resizes and close pass straight through to [delegate].
 */
internal open class OrderedTransport(
    private val delegate: TerminalTransport,
    private val scope: CoroutineScope,
) : TerminalTransport {

    private class Item(val bytes: ByteArray, val done: CompletableDeferred<Unit>) {
        /**
         * Set when the coroutine waiting on [done] is cancelled — the agent's write timeout,
         * a stopped task. The drain then skips the bytes, the same way the cancelled write
         * itself used to abort before reaching the transport.
         */
        @Volatile var abandoned = false
    }

    private val queue = Channel<Item>(Channel.UNLIMITED)
    private val writer: Job = scope.launch { drain() }

    override val output: Flow<ByteArray> = delegate.output
    override val exitStatus: StateFlow<Int?> = delegate.exitStatus

    private suspend fun drain() {
        for (item in queue) {
            if (item.abandoned) {
                item.done.complete(Unit)
                continue
            }
            try {
                delegate.write(item.bytes)
                item.done.complete(Unit)
            } catch (e: CancellationException) {
                // The session is going away with this write unfinished; release whoever
                // waits on it instead of leaving the await hanging.
                item.done.complete(Unit)
                throw e
            } catch (e: Exception) {
                // One failed write must not stop the ones behind it, matching how each
                // caller's own coroutine used to fail on its own.
                item.done.completeExceptionally(e)
            }
        }
    }

    /**
     * Enqueues [bytes] and suspends until they reached [delegate]. After [close] the write
     * is dropped, the same way the transports themselves drop input on a dead session.
     * Cancelling the wait marks the item abandoned so the drain skips it — a write whose
     * caller gave up must not land later, like the old per-write coroutine being cancelled.
     */
    override suspend fun write(bytes: ByteArray) {
        val item = Item(bytes, CompletableDeferred())
        if (!queue.trySend(item).isSuccess) return
        try {
            item.done.await()
        } catch (e: CancellationException) {
            item.abandoned = true
            throw e
        }
    }

    /**
     * The fire-and-forget half of [write] for callers that cannot suspend: the bytes join
     * the queue in call order right away, and a failed write still surfaces on [scope]
     * through a waiter, like the launch each send used to be.
     */
    fun offer(bytes: ByteArray) {
        val done = CompletableDeferred<Unit>()
        if (queue.trySend(Item(bytes, done)).isSuccess) {
            scope.launch { done.await() }
        }
    }

    override fun resize(columns: Int, rows: Int) = delegate.resize(columns, rows)

    /**
     * Stops this wrapper's writer without touching [delegate]: for a transport that lost
     * its attach race and is never handed to a session.
     */
    fun discard() = shutdown()

    override fun close() {
        delegate.close()
        shutdown()
    }

    private fun shutdown() {
        queue.close()
        writer.cancel()
        // Whatever is still queued is dropped the way a closed transport drops input;
        // completing the waiters keeps a pending write() from hanging on a gone session.
        while (true) {
            val item = queue.tryReceive().getOrNull() ?: break
            item.done.complete(Unit)
        }
    }
}

/**
 * Wraps [transport] in an [OrderedTransport]; a scripted transport keeps its script hooks
 * through the subclass so the agent's `as? ScriptedTransport` check still finds them.
 */
internal fun orderedTransport(transport: TerminalTransport, scope: CoroutineScope): OrderedTransport =
    if (transport is ScriptedTransport) {
        OrderedScriptedTransport(transport, scope)
    } else {
        OrderedTransport(transport, scope)
    }

private class OrderedScriptedTransport(
    private val scripted: ScriptedTransport,
    scope: CoroutineScope,
) : OrderedTransport(scripted, scope), ScriptedTransport {
    override fun markAiInput() = scripted.markAiInput()
    override fun programOutput(text: String) = scripted.programOutput(text)
}
