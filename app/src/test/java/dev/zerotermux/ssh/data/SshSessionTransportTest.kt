package dev.zerotermux.ssh.data

import dev.zerotermux.terminal.TerminalTransport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.consumeAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * [SshSessionTransport] outlives its channels: the workspace keeps collecting [output] across
 * reconnects, so only [SshSessionTransport.close] may end the collection — a channel swap must
 * not, and a channel whose own output ended must wait for its replacement.
 */
class SshSessionTransportTest {

    /** A channel whose output completes when it closes, like the real SSH channel does. */
    private class FakeChannel : TerminalTransport {
        private val outputChannel = Channel<ByteArray>(Channel.UNLIMITED)
        override val output: Flow<ByteArray> = outputChannel.consumeAsFlow()
        private val _exitStatus = MutableStateFlow<Int?>(null)
        override val exitStatus: StateFlow<Int?> = _exitStatus
        val closes = MutableStateFlow(0)

        override suspend fun write(bytes: ByteArray) = Unit
        override fun resize(columns: Int, rows: Int) = Unit
        override fun close() {
            closes.value++
            outputChannel.close()
        }

        fun emit(chunk: ByteArray) {
            outputChannel.trySend(chunk)
        }
    }

    private suspend fun awaitTrue(timeoutMs: Long = 10_000, ready: () -> Boolean) {
        withTimeout(timeoutMs) {
            while (!ready()) delay(25)
        }
    }

    @Test(timeout = 15_000)
    fun `a swapped channel keeps the output flowing`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val transport = SshSessionTransport(scope)
            val first = FakeChannel()
            transport.swapChannel(first)
            val collected = mutableListOf<ByteArray>()
            val job = launch { transport.output.collect { collected += it } }

            first.emit(byteArrayOf(1))
            awaitTrue { collected.size == 1 }

            val second = FakeChannel()
            transport.swapChannel(second)
            second.emit(byteArrayOf(2))
            awaitTrue { collected.size == 2 }
            assertEquals(1, first.closes.value)
            job.cancel()
        } finally {
            scope.cancel()
        }
    }

    @Test(timeout = 15_000)
    fun `closing the transport ends its output`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val transport = SshSessionTransport(scope)
            val channel = FakeChannel()
            transport.swapChannel(channel)
            val job = launch { transport.output.collect { } }

            // Give the collector a moment to attach to the channel's output.
            delay(100)
            transport.close()
            withTimeout(10_000) { job.join() }
        } finally {
            scope.cancel()
        }
    }
}
