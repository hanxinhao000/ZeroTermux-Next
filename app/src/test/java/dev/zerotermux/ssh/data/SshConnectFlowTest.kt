package dev.zerotermux.ssh.data

import dev.zerotermux.ssh.AuthStep
import dev.zerotermux.ssh.HostKey
import dev.zerotermux.ssh.HostQuestions
import dev.zerotermux.ssh.SshAuthFlow
import dev.zerotermux.ssh.SshAuthMethod
import dev.zerotermux.ssh.SshAuthState
import dev.zerotermux.ssh.SshAuthentication
import dev.zerotermux.ssh.SshConnectCallbacks
import dev.zerotermux.ssh.SshConnectException
import dev.zerotermux.ssh.SshHost
import dev.zerotermux.ssh.SshKeyType
import dev.zerotermux.terminal.TerminalTransport
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Drives [SshConnectFlow] with a scripted `connect` instead of a server: the script plays the
 * connector's part — presenting a host key, asking for secrets, asking questions — while the
 * test answers through the flow's submit functions, the way the dialog does.
 */
class SshConnectFlowTest {

    private val scope = CoroutineScope(kotlinx.coroutines.Dispatchers.Default)
    private val keyStore = SshKeyStore(MemoryStorage(), MemorySealer(), showExamples = false)

    private class MemoryStorage : KeyValueStorage {
        private val values = mutableMapOf<String, String>()
        override fun getString(key: String): String? = values[key]
        override fun putString(key: String, value: String) {
            values[key] = value
        }
        override fun remove(key: String) {
            values.remove(key)
        }
    }

    private class MemorySealer : PrivateKeySealer {
        override fun seal(plain: ByteArray): ByteArray = plain.copyOf()
        override fun open(sealed: ByteArray): ByteArray = sealed.copyOf()
    }

    private class FakeSession : SshClientSession {
        override val disconnected: Flow<Throwable?> = MutableStateFlow<Throwable?>(null)
        override suspend fun openTerminal(columns: Int, rows: Int): TerminalTransport =
            throw UnsupportedOperationException()
        override suspend fun readOsRelease() = null
        override suspend fun openSftp(): SshFileStore = throw UnsupportedOperationException()
        override suspend fun disconnect() = Unit
    }

    private fun host(method: SshAuthMethod = SshAuthMethod.Password, keyId: String? = null) = SshHost(
        id = "h", name = "h", address = "host.example", username = "user", port = 22,
        authentication = SshAuthentication(method, keyId),
    )

    private fun newFlow(
        host: SshHost,
        connect: suspend (SshConnectCallbacks) -> SshClientSession,
        store: SshKeyStore = keyStore,
        onTrustHostKey: (HostKey) -> Unit = {},
        onConnected: (SshClientSession, String?, dev.zerotermux.ssh.SshKey?) -> Unit = { _, _, _ -> },
    ) = SshConnectFlow(
        host = host,
        keyStore = store,
        scope = scope,
        onTrustHostKey = onTrustHostKey,
        onConnected = onConnected,
        connect = { _, callbacks -> connect(callbacks) },
    )

    private suspend fun await(flow: SshAuthFlow, predicate: (SshAuthState) -> Boolean): SshAuthState =
        withTimeout(10_000) { flow.state.first(predicate) }

    private suspend fun awaitStep(flow: SshAuthFlow, step: AuthStep): SshAuthState =
        await(flow) { it.step == step }

    @Test(timeout = 30_000)
    fun `a new host key waits for trust, then the password, then succeeds`() = runBlocking {
        val presented = HostKey("ED25519", "SHA256:abc")
        val trusted = mutableListOf<HostKey>()
        val connected = mutableListOf<Pair<SshClientSession, String?>>()
        val flow = newFlow(
            host(),
            connect = { callbacks ->
                val accepted = callbacks.confirmHostKey(presented, null)
                assertTrue(accepted)
                assertEquals("pw", callbacks.password())
                FakeSession()
            },
            onTrustHostKey = { trusted += it },
            onConnected = { session, password, _ -> connected += session to password },
        )
        try {
            val keyStep = awaitStep(flow, AuthStep.HostKeyNew)
            assertEquals(presented, keyStep.presented)
            flow.trustHostKey()
            awaitStep(flow, AuthStep.Password)
            flow.submitSecret("pw")
            assertTrue(withTimeout(10_000) { flow.state.first { it.succeeded } }.succeeded)
            assertEquals(listOf(presented), trusted)
            assertEquals("pw", connected.single().second)
        } finally {
            flow.cancel()
        }
    }

    @Test(timeout = 30_000)
    fun `a stored host key skips the prompt entirely`() = runBlocking {
        val presented = HostKey("ED25519", "SHA256:abc")
        var asked = false
        val flow = newFlow(
            host().copy(hostKey = presented),
            connect = { callbacks ->
                // The connector itself accepts a matching stored key without asking.
                if (callbacks.confirmHostKey(presented, presented)) {
                    asked = true
                }
                assertEquals("pw", callbacks.password())
                FakeSession()
            },
        )
        try {
            awaitStep(flow, AuthStep.Password)
            flow.submitSecret("pw")
            assertTrue(withTimeout(10_000) { flow.state.first { it.succeeded } }.succeeded)
            assertTrue(asked)
        } finally {
            flow.cancel()
        }
    }

    @Test(timeout = 30_000)
    fun `a changed host key is shown and canceling ends the attempt`() = runBlocking {
        val stored = HostKey("ED25519", "SHA256:old")
        val presented = HostKey("ED25519", "SHA256:new")
        val flow = newFlow(
            host().copy(hostKey = stored),
            connect = { callbacks ->
                callbacks.confirmHostKey(presented, stored)
                callbacks.password()
                FakeSession()
            },
        )
        try {
            val step = awaitStep(flow, AuthStep.HostKeyChanged)
            assertEquals(presented, step.presented)
            // "Don't connect" closes the dialog, which cancels the attempt.
            flow.cancel()
            assertEquals(AuthStep.Canceled, await(flow) { it.step == AuthStep.Canceled }.step)
        } finally {
            flow.cancel()
        }
    }

    @Test(timeout = 30_000)
    fun `trusting a changed host key replaces the stored one`() = runBlocking {
        val stored = HostKey("ED25519", "SHA256:old")
        val presented = HostKey("ED25519", "SHA256:new")
        val trusted = mutableListOf<HostKey>()
        val flow = newFlow(
            host().copy(hostKey = stored),
            connect = { callbacks ->
                assertTrue(callbacks.confirmHostKey(presented, stored))
                callbacks.password()
                FakeSession()
            },
            onTrustHostKey = { trusted += it },
        )
        try {
            awaitStep(flow, AuthStep.HostKeyChanged)
            flow.trustHostKey()
            awaitStep(flow, AuthStep.Password).let { flow.submitSecret("pw") }
            assertTrue(withTimeout(10_000) { flow.state.first { it.succeeded } }.succeeded)
            assertEquals(listOf(presented), trusted)
        } finally {
            flow.cancel()
        }
    }

    @Test(timeout = 30_000)
    fun `a wrong password re-asks with the wrong-secret mark`() = runBlocking {
        val supplied = mutableListOf<String?>()
        val flow = newFlow(
            host(),
            connect = { callbacks ->
                callbacks.confirmHostKey(HostKey("ED25519", "SHA256:x"), null)
                // The connector asks again inside one connect call after a rejection.
                callbacks.password()
                callbacks.password()
                FakeSession()
            },
            onConnected = { _, password, _ -> supplied += password },
        )
        try {
            awaitStep(flow, AuthStep.HostKeyNew).let { flow.trustHostKey() }
            val first = awaitStep(flow, AuthStep.Password)
            assertTrue(!first.wrongSecret)
            flow.submitSecret("bad")
            val second = await(flow) { it.step == AuthStep.Password && it.round != first.round }
            assertTrue(second.wrongSecret)
            flow.submitSecret("good")
            assertTrue(withTimeout(10_000) { flow.state.first { it.succeeded } }.succeeded)
            assertEquals("good", supplied.single())
        } finally {
            flow.cancel()
        }
    }

    @Test(timeout = 30_000)
    fun `server questions are answered and a null answer fails`() = runBlocking {
        val questions = HostQuestions("Two-factor", "Enter the code.", emptyList())
        val flow = newFlow(
            host(),
            connect = { callbacks ->
                callbacks.confirmHostKey(HostKey("ED25519", "SHA256:x"), null)
                val answers = callbacks.questions(questions)
                if (answers == null) {
                    throw SshConnectException(SshConnectException.Kind.AuthFailed, "no answers")
                }
                FakeSession()
            },
        )
        try {
            awaitStep(flow, AuthStep.HostKeyNew).let { flow.trustHostKey() }
            val step = awaitStep(flow, AuthStep.Questions)
            assertEquals(questions, step.questions)
            flow.submitAnswers(listOf("123456"))
            assertTrue(withTimeout(10_000) { flow.state.first { it.succeeded } }.succeeded)
        } finally {
            flow.cancel()
        }
    }

    @Test(timeout = 30_000)
    fun `a connect failure lands on Failed and retry restarts`() = runBlocking {
        val attempts = AtomicInteger()
        val flow = newFlow(
            host(),
            connect = { callbacks ->
                if (attempts.incrementAndGet() == 1) {
                    throw SshConnectException(SshConnectException.Kind.Connect, "unreachable")
                }
                callbacks.confirmHostKey(HostKey("ED25519", "SHA256:x"), null)
                callbacks.password()
                FakeSession()
            },
        )
        try {
            val failed = awaitStep(flow, AuthStep.Failed)
            assertEquals(SshConnectException.Kind.Connect, failed.failure)
            flow.retry()
            awaitStep(flow, AuthStep.HostKeyNew).let { flow.trustHostKey() }
            awaitStep(flow, AuthStep.Password).let { flow.submitSecret("pw") }
            assertTrue(withTimeout(10_000) { flow.state.first { it.succeeded } }.succeeded)
            assertEquals(2, attempts.get())
        } finally {
            flow.cancel()
        }
    }

    @Test(timeout = 30_000)
    fun `canceling a pending password prompt ends as Canceled`() = runBlocking {
        val flow = newFlow(
            host(),
            connect = { callbacks ->
                callbacks.confirmHostKey(HostKey("ED25519", "SHA256:x"), null)
                callbacks.password()
                FakeSession()
            },
        )
        awaitStep(flow, AuthStep.HostKeyNew).let { flow.trustHostKey() }
        awaitStep(flow, AuthStep.Password)
        flow.cancel()
        assertEquals(AuthStep.Canceled, await(flow) { it.step == AuthStep.Canceled }.step)
        flow.cancel()
    }

    @Test(timeout = 60_000)
    fun `a passphrase-protected key asks until the store opens it`() = runBlocking {
        val generated = runBlocking { keyStore.generateKey("laptop", SshKeyType.Ed25519, "s3cret") }
        val flow = newFlow(
            host(SshAuthMethod.Key, generated.id),
            connect = { callbacks ->
                callbacks.confirmHostKey(HostKey("ED25519", "SHA256:x"), null)
                val offered = callbacks.publicKeys().single()
                assertEquals(generated.id, offered.id)
                val identity = callbacks.identity(offered)
                assertTrue(identity is dev.zerotermux.ssh.SshIdentity)
                FakeSession()
            },
        )
        try {
            awaitStep(flow, AuthStep.HostKeyNew).let { flow.trustHostKey() }
            val first = awaitStep(flow, AuthStep.Passphrase)
            assertTrue(!first.wrongSecret)
            flow.submitSecret("wrong")
            val second = await(flow) { it.step == AuthStep.Passphrase && it.round != first.round }
            assertTrue(second.wrongSecret)
            flow.submitSecret("s3cret")
            assertTrue(withTimeout(10_000) { flow.state.first { it.succeeded } }.succeeded)
        } finally {
            flow.cancel()
        }
    }

    @Test(timeout = 30_000)
    fun `an unlocked passphrase key signs again without asking`() = runBlocking {
        val generated = runBlocking { keyStore.generateKey("laptop", SshKeyType.Ed25519, "s3cret") }
        val flow = newFlow(
            host(SshAuthMethod.Key, generated.id),
            connect = { callbacks ->
                callbacks.confirmHostKey(HostKey("ED25519", "SHA256:x"), null)
                // The first call unlocks with the passphrase; the second must reuse the
                // unlocked key instead of prompting again — or accepting any input.
                val offered = callbacks.publicKeys().single()
                assertTrue(callbacks.identity(offered) is dev.zerotermux.ssh.SshIdentity)
                assertTrue(callbacks.identity(offered) is dev.zerotermux.ssh.SshIdentity)
                FakeSession()
            },
        )
        try {
            awaitStep(flow, AuthStep.HostKeyNew).let { flow.trustHostKey() }
            awaitStep(flow, AuthStep.Passphrase)
            flow.submitSecret("s3cret")
            assertTrue(withTimeout(10_000) { flow.state.first { it.succeeded } }.succeeded)
        } finally {
            flow.cancel()
        }
    }

    @Test(timeout = 60_000)
    fun `fallback keys are offered configured first, then P-384 Ed25519 RSA`() = runBlocking {
        val store = SshKeyStore(MemoryStorage(), MemorySealer(), showExamples = false)
        val p384 = runBlocking { store.generateKey("p384", SshKeyType.EcdsaP384, null) }
        val ed25519 = runBlocking { store.generateKey("ed25519", SshKeyType.Ed25519, null) }
        val rsa = runBlocking { store.generateKey("rsa", SshKeyType.Rsa, null) }
        // Example and security keys exist in the store but must never be offered.
        store.setExamples(true)
        store.registerSecurityKey("token", pin = false)
        val offered = mutableListOf<List<String>>()
        val flow = newFlow(
            host(SshAuthMethod.Key, ed25519.id),
            store = store,
            connect = { callbacks ->
                callbacks.confirmHostKey(HostKey("ED25519", "SHA256:x"), null)
                offered += callbacks.publicKeys().map { it.id }
                FakeSession()
            },
        )
        try {
            awaitStep(flow, AuthStep.HostKeyNew).let { flow.trustHostKey() }
            assertTrue(withTimeout(10_000) { flow.state.first { it.succeeded } }.succeeded)
            // The configured key leads even though it is not the preferred type; the rest
            // follow the OpenSSH order, and neither example nor security keys appear.
            assertEquals(listOf(ed25519.id, p384.id, rsa.id), offered.single())
        } finally {
            flow.cancel()
        }
    }

    @Test(timeout = 60_000)
    fun `skipping a passphrase declines that key and the next candidate signs`() = runBlocking {
        val store = SshKeyStore(MemoryStorage(), MemorySealer(), showExamples = false)
        val protectedKey = runBlocking { store.generateKey("protected", SshKeyType.Ed25519, "s3cret") }
        val plainKey = runBlocking { store.generateKey("plain", SshKeyType.Rsa, null) }
        val tried = mutableListOf<String>()
        val connectedKeys = mutableListOf<dev.zerotermux.ssh.SshKey?>()
        val flow = newFlow(
            host(SshAuthMethod.Key, protectedKey.id),
            store = store,
            connect = { callbacks ->
                callbacks.confirmHostKey(HostKey("ED25519", "SHA256:x"), null)
                callbacks.publicKeys().forEach { key ->
                    tried += key.id
                    callbacks.identity(key)
                }
                FakeSession()
            },
            onConnected = { _, _, key -> connectedKeys += key },
        )
        try {
            awaitStep(flow, AuthStep.HostKeyNew).let { flow.trustHostKey() }
            val passphrase = awaitStep(flow, AuthStep.Passphrase)
            // The prompt names the fallback key being unwrapped, not the configured one.
            assertEquals("protected", passphrase.keyName)
            flow.skipSecret()
            assertTrue(withTimeout(10_000) { flow.state.first { it.succeeded } }.succeeded)
            assertEquals(listOf(protectedKey.id, plainKey.id), tried)
            assertEquals(plainKey.id, connectedKeys.single()?.id)
        } finally {
            flow.cancel()
        }
    }
}
