package io.zerotermux.next.ssh.data

import android.util.Base64
import java.security.MessageDigest
import io.zerotermux.next.ssh.HostKey
import io.zerotermux.next.ssh.HostPrompt
import io.zerotermux.next.ssh.HostQuestions
import io.zerotermux.next.ssh.SshAuthenticator
import io.zerotermux.next.ssh.SshHost
import io.zerotermux.next.ssh.SshKey
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * Answers as if a security key were connected and then touched, after the time a person would
 * take, and accepts every passphrase, PIN and answer. Each host presents a fixed host key derived
 * from its address. The switches reproduce a key that never answers, checks that always fail, a
 * host whose key changed and a host that asks questions. They live here, not in a screen's
 * state, so the debug page always shows what the mock is doing; they last until the process ends.
 */
internal object MockSshAuthenticator : SshAuthenticator {
    /** Insert and touch never return, so the waiting steps time out. */
    val keyNotResponding = MutableStateFlow(false)
    /** Passphrase, PIN and answer checks fail. */
    val rejectSecrets = MutableStateFlow(false)
    /** Every host presents a different key from the one it presented before. */
    val hostKeyChanged = MutableStateFlow(false)
    /** Every host asks for a one-time code after sign-in. */
    val askQuestions = MutableStateFlow(false)

    override suspend fun hostKey(host: SshHost): HostKey {
        delay(700)
        return mockHostKey(host.address, changed = hostKeyChanged.value)
    }

    override suspend fun questions(host: SshHost): HostQuestions? {
        delay(400)
        if (!askQuestions.value) return null
        return HostQuestions(
            name = "",
            instruction = "Two-factor authentication is required for ${host.username}.",
            prompts = listOf(HostPrompt("Verification code: ", echo = false)),
        )
    }

    override suspend fun checkAnswers(host: SshHost, answers: List<String>): Boolean = check()

    override suspend fun keyConnected() {
        if (keyNotResponding.value) awaitCancellation() else delay(1_500)
    }

    override suspend fun keyTouched() {
        if (keyNotResponding.value) awaitCancellation() else delay(2_000)
    }

    override suspend fun checkPassphrase(key: SshKey, passphrase: String): Boolean = check()

    override suspend fun checkPin(key: SshKey, pin: String): Boolean = check()

    private suspend fun check(): Boolean {
        delay(600)
        return !rejectSecrets.value
    }
}

/** The ED25519 host key a mock host presents: stable per address, different when [changed]. */
internal fun mockHostKey(address: String, changed: Boolean = false): HostKey {
    val seed = (if (changed) "reinstalled:" else "") + address.lowercase()
    val digest = MessageDigest.getInstance("SHA-256").digest(seed.toByteArray())
    return HostKey("ED25519", "SHA256:" + Base64.encodeToString(digest, Base64.NO_WRAP or Base64.NO_PADDING))
}
