package dev.zerotermux.ssh.data

import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.connectbot.sshlib.AuthHandler
import org.connectbot.sshlib.AuthPublicKey
import org.connectbot.sshlib.AuthResult
import org.connectbot.sshlib.ConnectResult
import org.connectbot.sshlib.HostKeyVerifier
import org.connectbot.sshlib.KeyboardInteractiveCallback
import org.connectbot.sshlib.PublicKey
import org.connectbot.sshlib.SftpResult
import org.connectbot.sshlib.SshClient
import org.connectbot.sshlib.SshClientConfig
import dev.zerotermux.ssh.HostKey
import dev.zerotermux.ssh.HostPrompt
import dev.zerotermux.ssh.HostQuestions
import dev.zerotermux.ssh.RemoteSystem
import dev.zerotermux.ssh.SshAuthMethod
import dev.zerotermux.ssh.SshConnectCallbacks
import dev.zerotermux.ssh.SshConnectException
import dev.zerotermux.ssh.SshHost
import dev.zerotermux.ssh.SshIdentity
import dev.zerotermux.ssh.SshKey
import dev.zerotermux.terminal.TerminalTransport

/**
 * Establishes real SSH connections through ConnectBot's cbssh library. The library's types
 * stay inside `ssh/data`; callers see [SshHost], [SshConnectCallbacks], [SshClientSession] and
 * [TerminalTransport] only.
 *
 * One connector serves any number of hosts and can connect to the same host again after a
 * drop; each [connect] builds a fresh client, so nothing here remembers a connection.
 */
internal class SshConnector(
    /** SSH_MSG_IGNORE heartbeat interval; 0 disables it. */
    private val keepAliveIntervalMs: Long = DEFAULT_KEEP_ALIVE_INTERVAL_MS,
) {
    /**
     * Reaches [host], checks its host key through [callbacks], signs in with the method
     * [host] selected and answers the server's questions. Returns the live connection, or
     * throws [SshConnectException].
     *
     * A rejected sign-in is retried so a wrong password or code can be re-asked, up to
     * [MAX_AUTH_ATTEMPTS] rounds; an attempt in which the callbacks supplied nothing ends the
     * connection instead, so declining everything cannot loop.
     *
     * [handshakeTimeoutMs] bounds the whole connect-and-sign-in exchange; 0 waits forever,
     * which only the interactive path may afford — a person can take as long as they need
     * on a host-key prompt, while an unattended connect must not hang on a silent peer.
     */
    suspend fun connect(
        host: SshHost,
        callbacks: SshConnectCallbacks,
        handshakeTimeoutMs: Long = 0L,
    ): SshClientSession {
        // cbssh opens its socket on the caller's thread; Android throws
        // NetworkOnMainThreadException when that thread is the main one.
        val produced = AtomicReference<SshClientSession?>()
        try {
            return withContext(Dispatchers.IO) {
                connect0(host, callbacks, handshakeTimeoutMs).also { produced.set(it) }
            }
        } catch (e: CancellationException) {
            // withContext throws the result away when the caller is already gone; a connection
            // that finished anyway must not stay open.
            produced.get()?.let { session ->
                withContext(NonCancellable) {
                    try {
                        session.disconnect()
                    } catch (_: Exception) {
                    }
                }
            }
            throw e
        }
    }

    private suspend fun connect0(
        host: SshHost,
        callbacks: SshConnectCallbacks,
        handshakeTimeoutMs: Long,
    ): SshClientSession {
        val serverAddress = host.address
        val serverPort = host.port
        val method = host.authentication.method
        val client = SshClient(
            SshClientConfig {
                // `host` and `keepAliveIntervalMs` would otherwise bind to this lambda's
                // receiver or the connect() parameter instead of the intended side.
                this.host = serverAddress
                port = serverPort
                hostKeyVerifier = PresentedHostKey(host, callbacks)
                clientVersion = CLIENT_VERSION
                this.keepAliveIntervalMs = this@SshConnector.keepAliveIntervalMs
                // cbssh prefers keyboard-interactive whenever the server offers it, which
                // would bypass the password callback for a password sign-in; ask for the
                // plain password method first when that is the chosen method.
                preferPasswordAuth = method == SshAuthMethod.Password
                this.handshakeTimeoutMs = handshakeTimeoutMs
            },
        )

        try {
            if (handshakeTimeoutMs > 0L) {
                return withTimeoutOrNull(handshakeTimeoutMs) {
                    connectAndAuthenticate(client, host, callbacks, method)
                } ?: throw SshConnectException(
                    SshConnectException.Kind.Connect,
                    "connection timed out",
                )
            }
            return connectAndAuthenticate(client, host, callbacks, method)
        } catch (e: Exception) {
            // A failed connect must not leave the transport open; disconnect even when the
            // caller's coroutine is being cancelled.
            withContext(NonCancellable) {
                try {
                    client.disconnect()
                } catch (_: Exception) {
                }
            }
            throw e
        }
    }

    private suspend fun connectAndAuthenticate(
        client: SshClient,
        host: SshHost,
        callbacks: SshConnectCallbacks,
        method: SshAuthMethod,
    ): SshClientSession {
        when (val connectResult = client.connect()) {
            ConnectResult.Success -> Unit
            is ConnectResult.HostKeyRejected -> throw SshConnectException(
                SshConnectException.Kind.HostKeyRefused,
                "the host key was refused",
            )
            is ConnectResult.AlgorithmMismatch -> throw SshConnectException(
                SshConnectException.Kind.Connect,
                connectResult.message,
            )
            is ConnectResult.TransportError -> throw SshConnectException(
                SshConnectException.Kind.Connect,
                connectResult.cause.message ?: "the transport failed",
                connectResult.cause,
            )
            is ConnectResult.ProtocolError -> throw SshConnectException(
                SshConnectException.Kind.Connect,
                connectResult.message,
                connectResult.cause,
            )
        }

        var attempts = 0
        while (true) {
            attempts++
            val handler = ConnectAuthHandler(callbacks, method)
            when (val auth = client.authenticate(host.username, handler)) {
                AuthResult.Success -> return Connection(client)
                is AuthResult.Error -> {
                    val cause = auth.cause
                    if (cause is CancellationException) throw cause
                    throw SshConnectException(SshConnectException.Kind.Connect, auth.message, cause)
                }
                is AuthResult.Failure -> {
                    // Only an interactive password (or answers) may be re-asked: a
                    // rejected key cannot succeed again unchanged, and a silent callback
                    // has nothing new to offer.
                    val retryable = method == SshAuthMethod.Password && callbacks.allowsAuthRetry
                    if (!handler.suppliedCredentials || !retryable || attempts >= MAX_AUTH_ATTEMPTS) {
                        throw SshConnectException(
                            SshConnectException.Kind.AuthFailed,
                            "the server rejected every sign-in it allows",
                        )
                    }
                }
            }
        }
    }

    /**
     * Presents the server's host key as the app's [HostKey]: the algorithm in the display
     * style the rest of the app already uses, and the OpenSSH `SHA256:` fingerprint over the
     * wire blob. A key equal to the stored one is trusted without asking.
     */
    private class PresentedHostKey(
        private val host: SshHost,
        private val callbacks: SshConnectCallbacks,
    ) : HostKeyVerifier {
        override suspend fun verify(key: PublicKey): Boolean {
            val presented = HostKey(hostKeyAlgorithmName(key.type), hostKeyFingerprint(key.encoded))
            val known = host.hostKey
            if (known != null && known.fingerprint == presented.fingerprint) return true
            return callbacks.confirmHostKey(presented, known)
        }
    }

    /**
     * Feeds cbssh's auth flow from [SshConnectCallbacks] for the one method [method] names.
     * Key and security-key sign-in share the [SshIdentity] path; the difference between them
     * (waiting for the key, PIN, touch) happens inside [SshConnectCallbacks.identity].
     * [suppliedCredentials] records whether any callback produced material, which is how
     * [SshConnector.connect] tells a rejected answer from a declined one.
     *
     * Public-key sign-in offers every key [SshConnectCallbacks.publicKeys] lists; cbssh probes
     * them in order on this one connection and asks for a signature only on keys the server
     * accepts, so a declined identity simply moves the attempt to the next key.
     */
    private class ConnectAuthHandler(
        private val callbacks: SshConnectCallbacks,
        private val method: SshAuthMethod,
    ) : AuthHandler {
        var suppliedCredentials = false
            private set

        /** The offered keys by wire blob; the signature request may rename the algorithm. */
        private var offeredKeys: List<Pair<ByteArray, SshKey>> = emptyList()

        override suspend fun onPublicKeysNeeded(): List<AuthPublicKey> {
            if (method == SshAuthMethod.Password) return emptyList()
            offeredKeys = callbacks.publicKeys().mapNotNull { key ->
                val blob = runCatching { Base64.getMimeDecoder().decode(key.blob) }.getOrNull()
                    ?: return@mapNotNull null
                blob to key
            }
            return offeredKeys.map { (blob, key) -> AuthPublicKey(key.type.algorithm, blob) }
        }

        override suspend fun onSignatureRequest(key: AuthPublicKey, dataToSign: ByteArray): ByteArray? {
            val offered = offeredKeys.firstOrNull { (blob, _) -> blob.contentEquals(key.publicKeyBlob) }
                ?.second ?: return null
            val identity = callbacks.identity(offered) ?: return null
            suppliedCredentials = true
            return identity.sign(dataToSign)
        }

        override suspend fun onKeyboardInteractivePrompt(
            name: String,
            instruction: String,
            prompts: List<KeyboardInteractiveCallback.Prompt>,
        ): List<String>? {
            val questions = HostQuestions(
                name = name,
                instruction = instruction,
                prompts = prompts.map { HostPrompt(it.text, it.echo) },
            )
            return callbacks.questions(questions).also { if (it != null) suppliedCredentials = true }
        }

        override suspend fun onPasswordNeeded(): String? {
            if (method != SshAuthMethod.Password) return null
            return callbacks.password().also { if (it != null) suppliedCredentials = true }
        }
    }

    private class Connection(
        private val client: SshClient,
    ) : SshClientSession {
        // Resize and exit-status work are best-effort after the channel or connection dies;
        // the handler keeps their expected failures out of the default handler.
        private val scope = CoroutineScope(
            SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, _ -> },
        )

        override val disconnected: Flow<Throwable?> = client.disconnectedFlow

        override suspend fun openTerminal(columns: Int, rows: Int): TerminalTransport {
            val session = client.openSession()
                ?: throw SshConnectException(
                    SshConnectException.Kind.Session,
                    "the server refused a session channel",
                )
            try {
                if (!session.requestPty(SshConnector.TERM_TYPE, columns, rows)) {
                    throw SshConnectException(
                        SshConnectException.Kind.Session,
                        "the server refused a terminal",
                    )
                }
                if (!session.requestShell()) {
                    throw SshConnectException(
                        SshConnectException.Kind.Session,
                        "the server refused a shell",
                    )
                }
            } catch (e: Exception) {
                session.close()
                if (e is CancellationException || e is SshConnectException) throw e
                throw SshConnectException(
                    SshConnectException.Kind.Session,
                    e.message ?: "the channel could not be opened",
                    e,
                )
            }
            return SshTerminalTransport(session, scope)
        }

        override suspend fun readOsRelease(): RemoteSystem? {
            val session = client.openSession() ?: return null
            try {
                if (!session.requestExec(OS_RELEASE_COMMAND)) return null
                val text = StringBuilder()
                var received = 0
                var overflow = false
                // A server that accepts the exec but never runs it must not hang the caller,
                // and one that streams without end must not fill memory; os-release is a
                // few KB at most, so anything past the cap reads as unreadable.
                val read = withTimeoutOrNull(OS_RELEASE_TIMEOUT_MS) {
                    for (chunk in session.stdout) {
                        received += chunk.size
                        if (received > OS_RELEASE_LIMIT_BYTES) {
                            overflow = true
                            break
                        }
                        text.append(String(chunk, Charsets.UTF_8))
                    }
                }
                if (read == null || overflow) return null
                return parseOsRelease(text.toString())
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                return null
            } finally {
                session.close()
            }
        }

        override suspend fun openSftp(): SshFileStore =
            when (val result = client.openSftp()) {
                is SftpResult.Success -> SftpClientStore(result.value)
                is SftpResult.ServerError -> throw SshConnectException(
                    SshConnectException.Kind.Session,
                    "the server refused SFTP: ${result.message}",
                )
                is SftpResult.ProtocolError -> throw SshConnectException(
                    SshConnectException.Kind.Connect,
                    result.message,
                )
                is SftpResult.IoError -> throw SshConnectException(
                    SshConnectException.Kind.Connect,
                    result.cause.message ?: "the SFTP connection failed",
                    result.cause,
                )
            }

        override suspend fun disconnect() {
            try {
                withContext(Dispatchers.IO) { client.disconnect() }
            } finally {
                scope.cancel()
            }
        }
    }

    private companion object {
        init {
            Ed25519Provider.install()
        }

        const val CLIENT_VERSION = "SSH-2.0-ZeroTermuxNext"
        const val TERM_TYPE = "xterm-256color"
        const val DEFAULT_KEEP_ALIVE_INTERVAL_MS = 30_000L
        const val MAX_AUTH_ATTEMPTS = 3
        const val OS_RELEASE_COMMAND = "cat /etc/os-release"
        const val OS_RELEASE_TIMEOUT_MS = 15_000L
        const val OS_RELEASE_LIMIT_BYTES = 64 * 1024
    }
}

/**
 * `ID` and `PRETTY_NAME` out of an os-release file; values may be quoted and comments trail.
 * Anything without both fields is not a system the host icon can name.
 */
internal fun parseOsRelease(text: String): RemoteSystem? {
    var id: String? = null
    var prettyName: String? = null
    for (line in text.lineSequence()) {
        val trimmed = line.trim()
        if (trimmed.isEmpty() || trimmed.startsWith('#')) continue
        val separator = trimmed.indexOf('=')
        if (separator <= 0) continue
        val key = trimmed.substring(0, separator).trim()
        var value = trimmed.substring(separator + 1).trim()
        if (value.length >= 2 && value.first() == '"' && value.last() == '"') {
            value = value.substring(1, value.length - 1)
        }
        when (key) {
            "ID" -> id = value
            "PRETTY_NAME" -> prettyName = value
        }
        if (id != null && prettyName != null) break
    }
    return if (id.isNullOrBlank() || prettyName.isNullOrBlank()) null else RemoteSystem(id, prettyName)
}

/** `SHA256:` plus the Base64 fingerprint without padding, as `ssh-keygen -l` prints it. */
private fun hostKeyFingerprint(blob: ByteArray): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(blob)
    return "SHA256:" + Base64.getEncoder().withoutPadding().encodeToString(digest)
}

/** The display name a host key type gets in [HostKey.algorithm]; unknown types pass through. */
private fun hostKeyAlgorithmName(type: String): String = when {
    type == "ssh-ed25519" -> "ED25519"
    type == "ssh-rsa" || type.startsWith("rsa-sha2-") -> "RSA"
    type.startsWith("ecdsa-sha2-") -> "ECDSA"
    type == "ssh-dss" -> "DSA"
    else -> type
}
