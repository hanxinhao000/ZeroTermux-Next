package io.zerotermux.next.ssh.data

import io.zerotermux.next.ssh.SshAuthenticator
import io.zerotermux.next.ssh.SshKey
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * Answers as if a security key were connected and then touched, after the time a person would
 * take, and accepts every passphrase and PIN. The two switches reproduce a key that never
 * answers and checks that always fail. They live here, not in a screen's state, so the debug page
 * always shows what the mock is doing; they last until the process ends.
 */
internal object MockSshAuthenticator : SshAuthenticator {
    /** Insert and touch never return, so the waiting steps time out. */
    val keyNotResponding = MutableStateFlow(false)
    /** Passphrase and PIN checks fail. */
    val rejectSecrets = MutableStateFlow(false)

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
