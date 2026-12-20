package dev.zerotermux.verify

import java.util.PriorityQueue
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Delay
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.launch

/**
 * A single-threaded dispatcher on a virtual clock, for tests of code whose limits are delays
 * and timeouts (a 60 ms backoff, a 400 ms handshake). On the real clock such a test is a race
 * against the machine's load; here a delay never passes until everything that can run has
 * run, so the order of events is the same on every machine. kotlinx-coroutines-test does the
 * same job but is not a dependency of this project.
 *
 * Code under test is launched on this dispatcher (as its scope's context); [run] drives the
 * test body on it too and advances the clock only while every coroutine is waiting on a delay.
 */
@OptIn(InternalCoroutinesApi::class)
internal class VirtualTime : CoroutineDispatcher(), Delay {
    private class Task(val at: Long, val order: Long, val block: Runnable) {
        @Volatile var cancelled = false
    }

    private val queue = PriorityQueue<Task>(compareBy<Task>({ it.at }, { it.order }))
    private var counter = 0L

    /** Milliseconds of virtual time that have passed. */
    @Volatile var now = 0L
        private set

    override fun dispatch(context: CoroutineContext, block: Runnable) {
        schedule(0, block)
    }

    override fun scheduleResumeAfterDelay(timeMillis: Long, continuation: CancellableContinuation<Unit>) {
        val task = schedule(timeMillis) { continuation.resume(Unit) }
        continuation.invokeOnCancellation { task.cancelled = true }
    }

    override fun invokeOnTimeout(timeMillis: Long, block: Runnable, context: CoroutineContext): DisposableHandle {
        val task = schedule(timeMillis, block)
        return DisposableHandle { task.cancelled = true }
    }

    private fun schedule(delayMillis: Long, block: Runnable): Task = synchronized(queue) {
        Task(now + delayMillis.coerceAtLeast(0), counter++, block).also { queue.add(it) }
    }

    /** Runs the next task, moving the clock to it; false when nothing is scheduled. */
    private fun step(): Boolean {
        val task = synchronized(queue) {
            var next = queue.poll()
            while (next != null && next.cancelled) next = queue.poll()
            next
        } ?: return false
        if (task.at > now) now = task.at
        task.block.run()
        return true
    }

    /**
     * Runs [body] on this dispatcher and returns when it ends, rethrowing what it threw. A body
     * left waiting on something no scheduled task can deliver fails the test instead of hanging.
     */
    fun run(body: suspend () -> Unit) {
        var failure: Throwable? = null
        var finished = false
        CoroutineScope(this).launch {
            try {
                body()
            } catch (e: Throwable) {
                failure = e
            } finally {
                finished = true
            }
        }
        while (!finished) {
            check(now <= LIMIT_MS) { "the test body did not end within ${LIMIT_MS} ms of virtual time" }
            check(step()) { "the test body waits for something nothing scheduled can deliver" }
        }
        failure?.let { throw it }
    }

    private companion object {
        const val LIMIT_MS = 10 * 60_000L
    }
}
