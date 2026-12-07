package io.zerotermux.next.ssh.data

import io.zerotermux.next.ssh.AuthStep
import io.zerotermux.next.ssh.HostKey
import io.zerotermux.next.ssh.SshAuthMethod
import io.zerotermux.next.ssh.SshAuthentication
import io.zerotermux.next.ssh.SshAuthState
import io.zerotermux.next.ssh.SshAuthFlow
import io.zerotermux.next.ssh.SshHost
import io.zerotermux.next.ssh.SshKey
import io.zerotermux.next.ssh.SshKeyOrigin
import io.zerotermux.next.ssh.SshKeyType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Drives [MockSshAuthFlow] through the prototype's scripted authenticator: the step order the
 * dialog used to compute itself now comes from the flow, with the mock's timings and switches.
 */
class MockSshAuthFlowTest {

    private val scope = CoroutineScope(Dispatchers.Default)

    @After
    fun resetSwitches() {
        MockSshAuthenticator.keyNotResponding.value = false
        MockSshAuthenticator.rejectSecrets.value = false
        MockSshAuthenticator.hostKeyChanged.value = false
        MockSshAuthenticator.askQuestions.value = false
    }

    private fun host(
        method: SshAuthMethod = SshAuthMethod.Password,
        keyId: String? = null,
        hostKey: HostKey? = null,
    ) = SshHost(
        id = "example-test", name = "test", address = "nas.local", username = "admin", port = 22,
        authentication = SshAuthentication(method, keyId),
        hostKey = hostKey,
    )

    private fun protectedKey() = SshKey(
        id = "k", name = "k", type = SshKeyType.Rsa, origin = SshKeyOrigin.Imported,
        passphrase = true, pin = false, createdAt = 0, blob = "AAAA",
    )

    private fun securityKey() = SshKey(
        id = "sk", name = "sk", type = SshKeyType.Ed25519Sk, origin = SshKeyOrigin.Registered,
        passphrase = false, pin = true, createdAt = 0, blob = "AAAA",
    )

    private fun newFlow(h: SshHost, key: SshKey? = null, trusted: MutableList<HostKey> = mutableListOf()): MockSshAuthFlow {
        // Like the backend, trusting a key persists it so a retry sees the stored fingerprint.
        var current = h
        return MockSshAuthFlow(
            host = h,
            key = key,
            authenticator = MockSshAuthenticator,
            scope = scope,
            onTrustHostKey = { offered -> trusted += offered; current = current.copy(hostKey = offered) },
            currentHost = { current },
        )
    }

    private suspend fun await(flow: SshAuthFlow, predicate: (SshAuthState) -> Boolean): SshAuthState =
        withTimeout(15_000) { flow.state.first(predicate) }

    private suspend fun awaitStep(flow: SshAuthFlow, step: AuthStep): SshAuthState =
        await(flow) { it.step == step }

    @Test(timeout = 30_000)
    fun `a new host goes through key confirmation then succeeds`() = runBlocking {
        val trusted = mutableListOf<HostKey>()
        val flow = newFlow(host(), trusted = trusted)
        try {
            val keyStep = awaitStep(flow, AuthStep.HostKeyNew)
            assertTrue(keyStep.presented != null)
            flow.trustHostKey()
            assertTrue(withTimeout(15_000) { flow.state.first { it.succeeded } }.succeeded)
            assertEquals(listOf(keyStep.presented), trusted)
        } finally {
            flow.cancel()
        }
    }

    @Test(timeout = 30_000)
    fun `a stored host key skips confirmation`() = runBlocking {
        val offered = mockHostKey("nas.local")
        val flow = newFlow(host(hostKey = offered))
        try {
            // Straight to signing in; no HostKeyNew or HostKeyChanged is ever emitted.
            await(flow) { it.step == AuthStep.SigningIn || it.succeeded }
            assertTrue(withTimeout(15_000) { flow.state.first { it.succeeded } }.succeeded)
        } finally {
            flow.cancel()
        }
    }

    @Test(timeout = 30_000)
    fun `a changed host key asks again and trusting replaces it`() = runBlocking {
        MockSshAuthenticator.hostKeyChanged.value = true
        val stored = mockHostKey("nas.local")
        val trusted = mutableListOf<HostKey>()
        val flow = newFlow(host(hostKey = stored), trusted = trusted)
        try {
            val step = awaitStep(flow, AuthStep.HostKeyChanged)
            assertTrue(step.presented != null)
            assertTrue(step.presented != stored)
            flow.trustHostKey()
            assertTrue(withTimeout(15_000) { flow.state.first { it.succeeded } }.succeeded)
            assertEquals(listOf(step.presented), trusted)
        } finally {
            flow.cancel()
        }
    }

    @Test(timeout = 30_000)
    fun `questions mark wrong answers until the host accepts`() = runBlocking {
        MockSshAuthenticator.askQuestions.value = true
        MockSshAuthenticator.rejectSecrets.value = true
        val flow = newFlow(host())
        try {
            awaitStep(flow, AuthStep.HostKeyNew).let { flow.trustHostKey() }
            awaitStep(flow, AuthStep.Questions)
            flow.submitAnswers(listOf("000000"))
            val wrong = await(flow) { it.step == AuthStep.Questions && it.wrongSecret }
            assertTrue(wrong.questions != null)
            MockSshAuthenticator.rejectSecrets.value = false
            flow.submitAnswers(listOf("123456"))
            assertTrue(withTimeout(15_000) { flow.state.first { it.succeeded } }.succeeded)
        } finally {
            flow.cancel()
        }
    }

    @Test(timeout = 30_000)
    fun `a passphrase key asks until the check passes`() = runBlocking {
        MockSshAuthenticator.rejectSecrets.value = true
        val flow = newFlow(host(SshAuthMethod.Key, "k"), protectedKey())
        try {
            awaitStep(flow, AuthStep.HostKeyNew).let { flow.trustHostKey() }
            val first = awaitStep(flow, AuthStep.Passphrase)
            assertTrue(!first.wrongSecret)
            flow.submitSecret("bad")
            val second = await(flow) { it.step == AuthStep.Passphrase && it.wrongSecret }
            assertTrue(second.round != first.round)
            MockSshAuthenticator.rejectSecrets.value = false
            flow.submitSecret("good")
            assertTrue(withTimeout(15_000) { flow.state.first { it.succeeded } }.succeeded)
        } finally {
            flow.cancel()
        }
    }

    @Test(timeout = 60_000)
    fun `a security key goes connect, pin, touch, then succeeds`() = runBlocking {
        val flow = newFlow(host(SshAuthMethod.SecurityKey, "sk"), securityKey())
        try {
            awaitStep(flow, AuthStep.HostKeyNew).let { flow.trustHostKey() }
            awaitStep(flow, AuthStep.ConnectKey)
            awaitStep(flow, AuthStep.Pin)
            flow.submitSecret("1234")
            awaitStep(flow, AuthStep.Touch)
            assertTrue(withTimeout(20_000) { flow.state.first { it.succeeded } }.succeeded)
        } finally {
            flow.cancel()
        }
    }

    @Test(timeout = 30_000)
    fun `canceling mid-questions ends as Canceled and retry skips the trusted key`() = runBlocking {
        MockSshAuthenticator.askQuestions.value = true
        val trusted = mutableListOf<HostKey>()
        val flow = newFlow(host(), trusted = trusted)
        try {
            awaitStep(flow, AuthStep.HostKeyNew).let { flow.trustHostKey() }
            awaitStep(flow, AuthStep.Questions)
            flow.cancel()
            assertEquals(AuthStep.Canceled, await(flow) { it.step == AuthStep.Canceled }.step)
            flow.retry()
            // The trusted key is already stored, so the retry goes straight back to the
            // questions instead of asking for the fingerprint again.
            awaitStep(flow, AuthStep.Questions)
            flow.submitAnswers(listOf("123456"))
            assertTrue(withTimeout(15_000) { flow.state.first { it.succeeded } }.succeeded)
        } finally {
            flow.cancel()
        }
    }
}
