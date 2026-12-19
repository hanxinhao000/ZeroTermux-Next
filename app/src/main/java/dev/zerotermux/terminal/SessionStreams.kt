package dev.zerotermux.terminal

import dev.zerotermux.plugins.region.RegionCallOrigin
import dev.zerotermux.plugins.region.SessionStreamDirection
import dev.zerotermux.plugins.region.StreamBudgets
import dev.zerotermux.plugins.region.StreamRewrite
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * What a local session's plugin stream links look like from the terminal (protocol 3, 6.9).
 * The app wires it to the plugins' chains; SSH sessions have none.
 */
internal interface SessionStreamLinks {
    val budgets: StreamBudgets

    /** Whether a link rewrites [direction] now. Cheap: asked for every keystroke and output chunk. */
    fun linked(direction: SessionStreamDirection): Boolean

    /** Runs one chunk through the links; a faulty link is passed over, so this never fails. */
    suspend fun rewrite(direction: SessionStreamDirection, bytes: ByteArray, origin: RegionCallOrigin): StreamRewrite

    /** [direction]'s queue overflowed: its links are bypassed until they change. */
    fun fellBehind(direction: SessionStreamDirection)
}

/**
 * One local session's streams as the terminal feeds them. Input from the person in the app
 * and from the remote web page shares one ordered queue through the input links (plan E3:
 * the AI, MCP clients and plugins' session runs write the transport directly and never come
 * here); output rewriting is the session's [TerminalRuntime]'s, through [OutputRewritePipe].
 */
internal class SessionStreams(val links: SessionStreamLinks, private val scope: CoroutineScope) {

    private class Item(val bytes: ByteArray, val origin: RegionCallOrigin, val write: suspend (ByteArray) -> Unit)

    private val input = Channel<Item>(Channel.UNLIMITED)
    private val queuedInput = AtomicInteger()
    private var drain: Job? = null

    /**
     * Whether input has to go through [submitInput]: a link takes part, or earlier chunks
     * still wait for theirs, which a direct write would overtake.
     */
    fun interceptsInput(): Boolean = queuedInput.get() > 0 || links.linked(SessionStreamDirection.Input)

    /**
     * Queues one chunk (a keystroke, a commit, a paste) from [origin] behind the earlier ones.
     * [write] receives what the links settled on, in submission order whatever the source;
     * a chunk a link dropped never reaches it.
     */
    fun submitInput(bytes: ByteArray, origin: RegionCallOrigin, write: suspend (ByteArray) -> Unit) {
        if (bytes.isEmpty()) return
        if (queuedInput.addAndGet(bytes.size) > links.budgets.inputQueueBytes) {
            // The links cannot keep up with typing: hand input back unchanged rather than lag.
            links.fellBehind(SessionStreamDirection.Input)
        }
        synchronized(this) {
            if (drain == null) drain = scope.launch { drainInput() }
        }
        input.trySend(Item(bytes, origin, write))
    }

    private suspend fun drainInput() {
        for (item in input) {
            try {
                val outcome = if (links.linked(SessionStreamDirection.Input)) {
                    links.rewrite(SessionStreamDirection.Input, item.bytes, item.origin)
                } else {
                    StreamRewrite.Bytes(item.bytes)
                }
                if (outcome is StreamRewrite.Bytes && outcome.bytes.isNotEmpty()) item.write(outcome.bytes)
            } finally {
                queuedInput.addAndGet(-item.bytes.size)
            }
        }
    }

    /** The session ended: queued input goes with it. */
    fun close() {
        input.close()
        drain?.cancel()
    }
}

/**
 * Output on its way to the person's screen through the `session.output@1` links. Chunks
 * queue in order; each one handed to the links ends on a clean boundary (no UTF-8 character
 * or escape sequence cut, by [OutputStreamScanner]), and a tail cut inside one waits
 * [StreamBudgets.tailWaitMs] for the rest before it goes as it is. Past
 * [StreamBudgets.outputQueueBytes] waiting, the links are bypassed and output flows as the
 * session wrote it. [emit] receives what the screen shows, in order, on [scope].
 */
internal class OutputRewritePipe(
    private val links: SessionStreamLinks,
    scope: CoroutineScope,
    private val emit: suspend (ByteArray) -> Unit,
) {
    private val lock = Any()
    private var queue = ByteArray(INITIAL_CAPACITY)
    private var queued = 0

    /** The queue's prefix that ends on a clean boundary. */
    private var cleanEnd = 0
    private val scanner = OutputStreamScanner()
    private val one = ByteArray(1)
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val inFlight = AtomicInteger()
    private val job = scope.launch { run() }

    /** Whether bytes are queued or on their way: the collector keeps using the pipe until it is idle, to keep the order. */
    val busy: Boolean get() = inFlight.get() > 0 || synchronized(lock) { queued > 0 }

    /** Queues [chunk] behind the earlier ones; never waits. */
    fun offer(chunk: ByteArray) {
        if (chunk.isEmpty()) return
        val overflow = synchronized(lock) {
            if (queue.size - queued < chunk.size) queue = queue.copyOf(maxOf(queue.size * 2, queued + chunk.size))
            for (i in chunk.indices) {
                val b = chunk[i]
                queue[queued + i] = b
                one[0] = b
                scanner.feed(one)
                if (scanner.isClean) cleanEnd = queued + i + 1
            }
            queued += chunk.size
            queued > links.budgets.outputQueueBytes
        }
        if (overflow) links.fellBehind(SessionStreamDirection.Output)
        wake.trySend(Unit)
    }

    fun close() {
        job.cancel()
        wake.close()
    }

    private suspend fun run() {
        for (signal in wake) {
            while (true) {
                var piece = take(wholeOnly = false)
                if (piece == null) {
                    if (!hasTail()) break
                    // Only a cut tail is left: give the rest a moment to arrive, then send it as it is.
                    withTimeoutOrNull(links.budgets.tailWaitMs) { wake.receive() }
                    piece = take(wholeOnly = false) ?: take(wholeOnly = true) ?: break
                }
                inFlight.incrementAndGet()
                try {
                    val shown = if (links.linked(SessionStreamDirection.Output)) {
                        when (val outcome = links.rewrite(SessionStreamDirection.Output, piece, RegionCallOrigin.System)) {
                            is StreamRewrite.Bytes -> outcome.bytes
                            // Output links cannot drop output; the contract offers no cancel.
                            is StreamRewrite.Cancelled -> piece
                        }
                    } else {
                        piece
                    }
                    if (shown.isNotEmpty()) emit(shown)
                } finally {
                    inFlight.decrementAndGet()
                }
            }
        }
    }

    private fun hasTail(): Boolean = synchronized(lock) { queued > 0 }

    /** Takes the clean prefix, or with [wholeOnly] everything queued; null when there is none. */
    private fun take(wholeOnly: Boolean): ByteArray? = synchronized(lock) {
        val end = if (wholeOnly) queued else cleanEnd
        if (end == 0) return null
        val piece = queue.copyOf(end)
        System.arraycopy(queue, end, queue, 0, queued - end)
        queued -= end
        cleanEnd = if (wholeOnly) 0 else cleanEnd - end
        piece
    }

    private companion object {
        const val INITIAL_CAPACITY = 4096
    }
}
