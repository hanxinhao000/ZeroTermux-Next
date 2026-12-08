package dev.zerotermux.ssh

/**
 * What establishing a real SSH connection asks while it runs: the host key to check, then the
 * sign-in material for the method the host chose, then any questions the server asks. The
 * connector in `ssh/data` calls these in that order; the caller decides each answer, so the
 * same callbacks serve the connection dialog and later reconnects.
 *
 * A null answer (false for the host key) gives up that step. When the server still needs
 * something, the connection fails; when nothing was ever supplied, it fails without retrying.
 */
internal interface SshConnectCallbacks {
    /**
     * Whether a rejected sign-in may run another round for freshly supplied credentials —
     * a wrong password re-asked, a new answer to the server's questions. Callbacks that can
     * only repeat the same material, like a silent reconnect's, return false so a rejection
     * ends the attempt instead of looping on identical answers.
     */
    val allowsAuthRetry: Boolean get() = true

    /**
     * The server presented [presented]; [known] is the key stored for this host, null on the
     * first connection. Return false to refuse the connection. A presented key equal to
     * [known] is accepted without asking.
     */
    suspend fun confirmHostKey(presented: HostKey, known: HostKey?): Boolean

    /** The password for password sign-in; null skips password authentication. */
    suspend fun password(): String?

    /**
     * The stored keys public-key sign-in may try, most preferred first. The connector probes
     * each on the same connection and calls [identity] only for the keys the server accepts;
     * an empty list skips public-key authentication entirely.
     */
    suspend fun publicKeys(): List<SshKey>

    /**
     * The signing identity for [key], asking for a passphrase or waiting on a security key
     * when it needs one; null declines this key and the next candidate is tried.
     */
    suspend fun identity(key: SshKey): SshIdentity?

    /**
     * One round of keyboard-interactive questions from the server; return one answer per
     * prompt, or null to give up. Called once per round the server asks, which can be several.
     */
    suspend fun questions(questions: HostQuestions): List<String>?
}
