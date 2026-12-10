package dev.zerotermux.ssh

import dev.zerotermux.ssh.data.KeyValueStorage
import dev.zerotermux.ssh.data.PrivateKeySealer
import dev.zerotermux.ssh.data.SshConnector
import dev.zerotermux.ssh.data.SshKeyStore
import java.io.InputStream
import java.io.OutputStream
import java.math.BigInteger
import java.net.InetSocketAddress
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import net.i2p.crypto.eddsa.EdDSASecurityProvider
import org.apache.sshd.common.keyprovider.KeyPairProvider
import org.apache.sshd.server.Environment
import org.apache.sshd.server.ExitCallback
import org.apache.sshd.server.SshServer
import org.apache.sshd.server.auth.keyboard.InteractiveChallenge
import org.apache.sshd.server.auth.keyboard.KeyboardInteractiveAuthenticator
import org.apache.sshd.server.auth.password.PasswordAuthenticator
import org.apache.sshd.server.auth.pubkey.PublickeyAuthenticator
import org.apache.sshd.server.channel.ChannelSession
import org.apache.sshd.server.command.Command
import org.apache.sshd.server.command.CommandFactory
import org.apache.sshd.server.session.ServerSession
import org.apache.sshd.server.shell.ShellFactory
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Drives [SshConnector] against a local Apache MINA SSHD server: password, Ed25519 public
 * key and keyboard-interactive sign-in, host-key first trust and change, the shell channel
 * and disconnect notification.
 */
class SshConnectorTest {
    private val servers = mutableListOf<SshServer>()

    @After
    fun tearDown() {
        servers.forEach { runCatching { it.stop() } }
    }

    @Test(timeout = 60_000)
    fun `password sign-in opens a shell that echoes and reports the exit status`() = runBlocking {
        val shell = EchoShellFactory()
        val server = startServer(hostKeyPair(), shell) {
            passwordAuthenticator = PasswordAuthenticator { username, password, _ ->
                username == "user" && password == "s3cret"
            }
        }
        val callbacks = TestCallbacks().apply { passwordResult = "s3cret" }
        val connection = SshConnector().connect(sshHost(server), callbacks)

        val presented = callbacks.presentedKeys.single()
        assertEquals("ED25519", presented.algorithm)
        assertTrue(Regex("SHA256:[A-Za-z0-9+/]+").matches(presented.fingerprint))

        val transport = connection.openTerminal(80, 24)
        launch { transport.write("ping\n".toByteArray()) }
        withTimeout(10_000) {
            transport.output.first { String(it, Charsets.UTF_8).contains("ping") }
        }

        launch { transport.write("exit 42\n".toByteArray()) }
        val status = withTimeout(10_000) { transport.exitStatus.first { it != null } }
        assertEquals(42, status)
        connection.disconnect()
    }

    @Test(timeout = 60_000)
    fun `a wrong password is re-asked and the right one connects`() = runBlocking {
        val server = startServer(hostKeyPair(), EchoShellFactory()) {
            passwordAuthenticator = PasswordAuthenticator { _, password, _ -> password == "right" }
        }
        val answers = mutableListOf("wrong", "right")
        val callbacks = TestCallbacks().apply { passwordResult = null }
        callbacks.passwordAnswer = { answers.removeAt(0) }
        val connection = SshConnector().connect(sshHost(server), callbacks)
        assertEquals(2, callbacks.passwordCalls)
        connection.disconnect()
    }

    @Test(timeout = 60_000)
    fun `public key sign-in uses the provided identity`() = runBlocking {
        val clientKeys = clientKeyPair()
        val server = startServer(hostKeyPair(), EchoShellFactory()) {
            publickeyAuthenticator = PublickeyAuthenticator { username, key, _ ->
                username == "user" && key.encoded.contentEquals(clientKeys.public.encoded)
            }
        }
        val callbacks = TestCallbacks().apply { offer(TestIdentity(clientKeys)) }
        val host = sshHost(server).copy(authentication = SshAuthentication(SshAuthMethod.Key))
        val connection = SshConnector().connect(host, callbacks)
        connection.disconnect()
    }

    @Test(timeout = 60_000)
    fun `offered keys are probed in order and only the accepted one signs`() = runBlocking {
        val first = clientKeyPair()
        val second = clientKeyPair()
        val probes = CopyOnWriteArrayList<ByteArray>()
        val server = startServer(hostKeyPair(), EchoShellFactory()) {
            publickeyAuthenticator = PublickeyAuthenticator { username, key, _ ->
                probes += key.encoded
                username == "user" && key.encoded.contentEquals(second.public.encoded)
            }
        }
        val callbacks = TestCallbacks().apply {
            offer(TestIdentity(first))
            offer(TestIdentity(second))
        }
        val host = sshHost(server).copy(authentication = SshAuthentication(SshAuthMethod.Key))
        val connection = SshConnector().connect(host, callbacks)
        connection.disconnect()
        // The rejected key is probed once; the accepted one is probed and then verified.
        assertEquals(
            listOf(first.public.encoded.toList(), second.public.encoded.toList(), second.public.encoded.toList()),
            probes.map { it.toList() },
        )
        assertEquals(listOf("key-1"), callbacks.askedKeyIds)
    }

    @Test(timeout = 60_000)
    fun `a rejected public key is not retried`() = runBlocking {
        val clientKeys = clientKeyPair()
        val authCalls = AtomicInteger()
        val server = startServer(hostKeyPair(), EchoShellFactory()) {
            publickeyAuthenticator = PublickeyAuthenticator { _, _, _ ->
                authCalls.incrementAndGet()
                false
            }
        }
        val callbacks = TestCallbacks().apply { offer(TestIdentity(clientKeys)) }
        val host = sshHost(server).copy(authentication = SshAuthentication(SshAuthMethod.Key))
        try {
            SshConnector().connect(host, callbacks)
            fail("a rejected key must fail the connection")
        } catch (e: SshConnectException) {
            assertEquals(SshConnectException.Kind.AuthFailed, e.kind)
        }
        // One probe, one rejection, done: the same key cannot succeed again unchanged, and a
        // declined identity never reaches the signature step at all.
        assertEquals(1, authCalls.get())
        assertEquals(0, callbacks.identityCalls)
    }

    @Test(timeout = 60_000)
    fun `ecdsa p-384 public key sign-in uses the app identity`() = runBlocking {
        // The whole app path: the store generates and unlocks the key, the connector offers
        // its blob and verifies the SSH signature MINA checks against its own crypto.
        val store = SshKeyStore(MemoryKeyValueStorage(), PassthroughSealer(), showExamples = false)
        val key = store.generateKey("laptop", SshKeyType.EcdsaP384, null)
        val identity = (store.identity(key.id, null) as IdentityResult.Ready).identity
        val expected = ecdsaPublicKey(identity.publicKeyBlob)
        val server = startServer(hostKeyPair(), EchoShellFactory()) {
            publickeyAuthenticator = PublickeyAuthenticator { username, publicKey, _ ->
                username == "user" && publicKey.encoded.contentEquals(expected.encoded)
            }
        }
        val callbacks = TestCallbacks().apply { offer(identity) }
        val host = sshHost(server).copy(authentication = SshAuthentication(SshAuthMethod.Key))
        val connection = SshConnector().connect(host, callbacks)
        connection.disconnect()
    }

    @Test(timeout = 60_000)
    fun `keyboard-interactive questions can take multiple rounds`() = runBlocking {
        val expected = listOf("1111", "2222")
        var issued = 0
        val authenticator = object : KeyboardInteractiveAuthenticator {
            override fun generateChallenge(
                session: ServerSession,
                username: String,
                lang: String,
                subMethods: String,
            ): InteractiveChallenge {
                val index = issued++
                return InteractiveChallenge().apply {
                    interactionName = "Two-factor"
                    interactionInstruction = "Enter the code sent to your phone."
                    addPrompt("Code ${index + 1}: ", false)
                }
            }

            override fun authenticate(
                session: ServerSession,
                username: String,
                responses: MutableList<String>,
            ): Boolean = responses.size == 1 && responses[0] == expected.getOrNull(issued - 1)
        }
        val server = startServer(hostKeyPair(), EchoShellFactory()) {
            keyboardInteractiveAuthenticator = authenticator
        }
        val answers = mutableListOf(listOf("0000"), listOf("2222"))
        val callbacks = TestCallbacks().apply {
            questionsAnswer = { answers.removeAt(0) }
        }
        val connection = SshConnector().connect(sshHost(server), callbacks)

        assertEquals(2, callbacks.questionRounds.size)
        assertEquals("Two-factor", callbacks.questionRounds[0].name)
        assertEquals("Enter the code sent to your phone.", callbacks.questionRounds[0].instruction)
        assertEquals(listOf(HostPrompt("Code 1: ", echo = false)), callbacks.questionRounds[0].prompts)
        assertEquals(listOf(HostPrompt("Code 2: ", echo = false)), callbacks.questionRounds[1].prompts)
        connection.disconnect()
    }

    @Test(timeout = 60_000)
    fun `the first host key is confirmed then trusted silently`() = runBlocking {
        val server = startServer(hostKeyPair(), EchoShellFactory()) {
            passwordAuthenticator = PasswordAuthenticator { _, _, _ -> true }
        }
        val connector = SshConnector()
        val callbacks = TestCallbacks().apply { passwordResult = "anything" }
        val host = sshHost(server)

        val first = connector.connect(host, callbacks)
        assertEquals(1, callbacks.presentedKeys.size)
        assertNull(callbacks.knownKeys.single())
        val presented = callbacks.presentedKeys.single()
        first.disconnect()

        // The same SshConnector connects to the same host again; the stored key needs no prompt.
        val second = connector.connect(host.copy(hostKey = presented), callbacks)
        assertEquals(1, callbacks.presentedKeys.size)
        second.disconnect()
    }

    @Test(timeout = 60_000)
    fun `a changed host key reaches the callback with the stored one`() = runBlocking {
        val firstServer = startServer(hostKeyPair(), EchoShellFactory()) {
            passwordAuthenticator = PasswordAuthenticator { _, _, _ -> true }
        }
        val connector = SshConnector()
        val callbacks = TestCallbacks().apply { passwordResult = "anything" }
        val first = connector.connect(sshHost(firstServer), callbacks)
        val stored = callbacks.presentedKeys.single()
        first.disconnect()

        val secondServer = startServer(hostKeyPair(), EchoShellFactory())
        callbacks.hostKeyResult = false
        val changedHost = sshHost(secondServer).copy(hostKey = stored)
        try {
            connector.connect(changedHost, callbacks)
            fail("a refused host key must fail the connection")
        } catch (e: SshConnectException) {
            assertEquals(SshConnectException.Kind.HostKeyRefused, e.kind)
        }
        assertEquals(2, callbacks.presentedKeys.size)
        assertEquals(stored, callbacks.knownKeys[1])
        assertNotEquals(stored.fingerprint, callbacks.presentedKeys[1].fingerprint)
    }

    @Test(timeout = 60_000)
    fun `the shell channel gets the terminal type and size, and resize updates them`() = runBlocking {
        val shell = EchoShellFactory()
        val server = startServer(hostKeyPair(), shell) {
            passwordAuthenticator = PasswordAuthenticator { _, _, _ -> true }
        }
        val callbacks = TestCallbacks().apply { passwordResult = "anything" }
        val connection = SshConnector().connect(sshHost(server), callbacks)
        val transport = connection.openTerminal(80, 24)

        withTimeout(10_000) {
            while (shell.command?.environment?.getEnv()?.get(Environment.ENV_TERM) != "xterm-256color") {
                delay(50)
            }
        }
        transport.resize(100, 40)
        withTimeout(10_000) {
            while (true) {
                val env = shell.command?.environment?.getEnv()
                if (env != null &&
                    env.get(Environment.ENV_COLUMNS) == "100" &&
                    env.get(Environment.ENV_LINES) == "40"
                ) break
                delay(50)
            }
        }
        transport.close()
        connection.disconnect()
    }

    @Test(timeout = 60_000)
    fun `a dropped connection is reported`() = runBlocking {
        val server = startServer(hostKeyPair(), EchoShellFactory()) {
            passwordAuthenticator = PasswordAuthenticator { _, _, _ -> true }
        }
        val callbacks = TestCallbacks().apply { passwordResult = "anything" }
        val connection = SshConnector().connect(sshHost(server), callbacks)
        val transport = connection.openTerminal(80, 24)

        val dropped = CompletableDeferred<Unit>()
        val watcher = launch { connection.disconnected.collect { dropped.complete(Unit) } }
        delay(200)
        server.stop()
        withTimeout(10_000) { dropped.await() }
        watcher.cancel()
        transport.close()
        connection.disconnect()
    }

    /**
     * A server whose exec channel floods stdout must not fill memory: os-release is a few
     * KB, so output past the cap makes the read fail instead of parsing an unbounded string.
     */
    @Test(timeout = 60_000)
    fun `os-release output is capped`() = runBlocking {
        val payload = (
            "ID=debian\nPRETTY_NAME=\"Debian GNU/Linux 12\"\n" +
                "#".repeat(256 * 1024)
            ).toByteArray()
        val server = startServer(hostKeyPair(), EchoShellFactory()) {
            passwordAuthenticator = PasswordAuthenticator { _, _, _ -> true }
            commandFactory = CommandFactory { _, _ -> FloodCommand(payload) }
        }
        val callbacks = TestCallbacks().apply { passwordResult = "anything" }
        val connection = SshConnector().connect(sshHost(server), callbacks)
        assertNull(connection.readOsRelease())
        connection.disconnect()
    }

    @Test(timeout = 60_000)
    fun `declining every sign-in fails without retrying`() = runBlocking {
        val server = startServer(hostKeyPair(), EchoShellFactory()) {
            passwordAuthenticator = PasswordAuthenticator { _, _, _ -> true }
        }
        val callbacks = TestCallbacks()
        try {
            SshConnector().connect(sshHost(server), callbacks)
            fail("no credentials means no connection")
        } catch (e: SshConnectException) {
            assertEquals(SshConnectException.Kind.AuthFailed, e.kind)
        }
        // Asked once, declined once: no retry storm.
        assertEquals(1, callbacks.passwordCalls)
    }

    private fun sshHost(server: SshServer): SshHost = SshHost(
        id = "test",
        name = "test",
        address = "127.0.0.1",
        username = "user",
        port = server.boundPort(),
    )

    /** The port the acceptor actually bound; `getPort()` only reports the configured value. */
    private fun SshServer.boundPort(): Int =
        (boundAddresses.first() as InetSocketAddress).port

    private fun startServer(
        hostKey: KeyPair,
        shell: EchoShellFactory,
        configure: SshServer.() -> Unit = {},
    ): SshServer {
        val server = SshServer.setUpDefaultServer()
        server.host = "127.0.0.1"
        server.port = 0
        server.keyPairProvider = KeyPairProvider.wrap(hostKey)
        server.shellFactory = shell
        server.configure()
        server.start()
        servers += server
        return server
    }

    // MINA only accepts host keys from the eddsa provider, not the JDK's own Ed25519 keys.
    private val edDsaProvider = EdDSASecurityProvider()

    private fun hostKeyPair(): KeyPair =
        KeyPairGenerator.getInstance("EdDSA", edDsaProvider).apply { initialize(256) }.generateKeyPair()

    private fun clientKeyPair(): KeyPair =
        KeyPairGenerator.getInstance("Ed25519", "SunEC").generateKeyPair()

    /** JCA public key rebuilt from the SSH wire-format ECDSA blob the identity publishes. */
    private fun ecdsaPublicKey(blob: ByteArray): java.security.PublicKey {
        var offset = 0
        fun field(): ByteArray {
            val length = ((blob[offset].toInt() and 0xFF) shl 24) or
                ((blob[offset + 1].toInt() and 0xFF) shl 16) or
                ((blob[offset + 2].toInt() and 0xFF) shl 8) or
                (blob[offset + 3].toInt() and 0xFF)
            offset += 4
            val value = blob.copyOfRange(offset, offset + length)
            offset += length
            return value
        }
        assertEquals("ecdsa-sha2-nistp384", field().toString(Charsets.US_ASCII))
        assertEquals("nistp384", field().toString(Charsets.US_ASCII))
        val point = field()
        assertEquals(1 + 2 * 48, point.size)
        val params = AlgorithmParameters.getInstance("EC")
            .apply { init(ECGenParameterSpec("secp384r1")) }
            .getParameterSpec(ECParameterSpec::class.java)
        return KeyFactory.getInstance("EC").generatePublic(
            ECPublicKeySpec(
                ECPoint(
                    BigInteger(1, point.copyOfRange(1, 49)),
                    BigInteger(1, point.copyOfRange(49, 97)),
                ),
                params,
            ),
        )
    }

    private class MemoryKeyValueStorage : KeyValueStorage {
        private val values = mutableMapOf<String, String>()
        override fun getString(key: String): String? = values[key]
        override fun putString(key: String, value: String) {
            values[key] = value
        }
        override fun remove(key: String) {
            values.remove(key)
        }
    }

    private class PassthroughSealer : PrivateKeySealer {
        override fun seal(plain: ByteArray): ByteArray = plain.copyOf()
        override fun open(sealed: ByteArray): ByteArray = sealed.copyOf()
    }

    /** Answers the connector's questions; counts calls for the assertions. */
    private class TestCallbacks : SshConnectCallbacks {
        val presentedKeys = mutableListOf<HostKey>()
        val knownKeys = mutableListOf<HostKey?>()
        val questionRounds = mutableListOf<HostQuestions>()
        var passwordCalls = 0
        var hostKeyResult = true
        var passwordResult: String? = null
        var passwordAnswer: (() -> String?)? = null
        /** The keys offered for public-key sign-in, and the identity each resolves to. */
        val offeredKeys = mutableListOf<SshKey>()
        private val identities = mutableMapOf<String, SshIdentity>()
        var identityCalls = 0
        val askedKeyIds = mutableListOf<String>()
        var questionsAnswer: ((HostQuestions) -> List<String>?)? = null

        /** Offers [identity] for public-key sign-in under a fresh key id. */
        fun offer(identity: SshIdentity, id: String = "key-${offeredKeys.size}"): SshKey {
            val key = SshKey(
                id = id,
                name = id,
                type = when (identity.algorithm) {
                    "ecdsa-sha2-nistp384" -> SshKeyType.EcdsaP384
                    "ssh-ed25519" -> SshKeyType.Ed25519
                    else -> SshKeyType.Rsa
                },
                origin = SshKeyOrigin.Generated,
                passphrase = false,
                pin = false,
                createdAt = 0,
                blob = Base64.getEncoder().encodeToString(identity.publicKeyBlob),
            )
            offeredKeys += key
            identities[id] = identity
            return key
        }

        override suspend fun confirmHostKey(presented: HostKey, known: HostKey?): Boolean {
            presentedKeys += presented
            knownKeys += known
            return hostKeyResult
        }

        override suspend fun password(): String? {
            passwordCalls++
            return passwordAnswer?.invoke() ?: passwordResult
        }

        override suspend fun publicKeys(): List<SshKey> = offeredKeys.toList()

        override suspend fun identity(key: SshKey): SshIdentity? {
            identityCalls++
            askedKeyIds += key.id
            return identities[key.id]
        }

        override suspend fun questions(questions: HostQuestions): List<String>? {
            questionRounds += questions
            return questionsAnswer?.invoke(questions)
        }
    }

    /** An Ed25519 [SshIdentity] backed by a plain JCA key pair, for tests only. */
    private class TestIdentity(private val keyPair: KeyPair) : SshIdentity {
        override val algorithm = "ssh-ed25519"
        override val publicKeyBlob: ByteArray = run {
            // Ed25519's X.509 encoding is a fixed 12-byte header plus the 32-byte point,
            // which is exactly the blob SSH expects after the algorithm name.
            val point = keyPair.public.encoded.takeLast(32).toByteArray()
            sshString(algorithm.toByteArray(Charsets.US_ASCII)) + sshString(point)
        }

        override suspend fun sign(data: ByteArray): ByteArray {
            val signature = Signature.getInstance("Ed25519", "SunEC").run {
                initSign(keyPair.private)
                update(data)
                sign()
            }
            return sshString(algorithm.toByteArray(Charsets.US_ASCII)) + sshString(signature)
        }

        private fun sshString(payload: ByteArray): ByteArray {
            val out = ByteArray(4 + payload.size)
            out[0] = (payload.size ushr 24).toByte()
            out[1] = (payload.size ushr 16).toByte()
            out[2] = (payload.size ushr 8).toByte()
            out[3] = payload.size.toByte()
            payload.copyInto(out, destinationOffset = 4)
            return out
        }
    }

    /** A shell that copies input to output and exits on a line `exit <code>` or EOF. */
    private class EchoCommand : Command {
        var environment: Environment? = null
            private set

        private var input: InputStream? = null
        private var output: OutputStream? = null
        private var exitCallback: ExitCallback? = null
        private val finished = AtomicBoolean(false)

        override fun setInputStream(input: InputStream) {
            this.input = input
        }

        override fun setOutputStream(output: OutputStream) {
            this.output = output
        }

        override fun setErrorStream(err: OutputStream) = Unit

        override fun setExitCallback(callback: ExitCallback) {
            exitCallback = callback
        }

        override fun start(channel: ChannelSession, env: Environment) {
            environment = env
            val input = input
            val output = output
            if (input == null || output == null) {
                finish(1)
                return
            }
            thread(isDaemon = true, name = "echo-command") {
                val buffer = ByteArray(4096)
                val line = StringBuilder()
                try {
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                        output.flush()
                        for (index in 0 until read) {
                            when (val c = buffer[index].toInt().toChar()) {
                                '\n', '\r' -> {
                                    val text = line.toString().trim()
                                    line.setLength(0)
                                    EXIT_COMMAND.matchEntire(text)?.let { match ->
                                        finish(match.groupValues[1].toInt())
                                        return@thread
                                    }
                                }
                                else -> line.append(c)
                            }
                        }
                    }
                } catch (_: Exception) {
                    // The channel went away; nothing left to report.
                }
                finish(0)
            }
        }

        override fun destroy(channel: ChannelSession) = Unit

        private fun finish(code: Int) {
            if (finished.compareAndSet(false, true)) exitCallback?.onExit(code)
        }
    }

    @Test(timeout = 60_000)
    fun `silent connect times out when server accepts TCP and stalls during authentication`() = runBlocking {
        val authStarted = CompletableDeferred<Unit>()
        val releaseServer = CompletableDeferred<Unit>()
        val server = startServer(hostKeyPair(), EchoShellFactory()) {
            passwordAuthenticator = PasswordAuthenticator { _, _, _ ->
                authStarted.complete(Unit)
                // Simulate a server that completes KEX and then never replies to USERAUTH.
                runBlocking { releaseServer.await() }
                false
            }
        }
        val callbacks = TestCallbacks().apply { passwordResult = "s3cret" }
        try {
            val outcome = withTimeout(5_000) {
                try {
                    SshConnector().connect(sshHost(server), callbacks, handshakeTimeoutMs = 400L)
                    null
                } catch (e: SshConnectException) {
                    e
                }
            }
            assertEquals(SshConnectException.Kind.Connect, outcome?.kind)
        } finally {
            releaseServer.complete(Unit)
        }
    }

    @Test(timeout = 60_000)
    fun `interactive connect without timeout waits for slow user input`() = runBlocking {
        val server = startServer(hostKeyPair(), EchoShellFactory()) {
            passwordAuthenticator = PasswordAuthenticator { username, password, _ ->
                username == "user" && password == "s3cret"
            }
        }
        val callbacks = TestCallbacks().apply {
            passwordResult = null
            passwordAnswer = null
        }
        val slowCallbacks = object : SshConnectCallbacks by callbacks {
            override suspend fun password(): String {
                delay(600)
                return "s3cret"
            }
        }
        val connection = SshConnector().connect(sshHost(server), slowCallbacks, handshakeTimeoutMs = 0L)
        connection.disconnect()
    }

    @Test
    fun `os-release parsing reads id and pretty name`() {
        val debian = """
            PRETTY_NAME="Debian GNU/Linux 12 (bookworm)"
            NAME="Debian GNU/Linux"
            ID=debian
            VERSION_ID="12"
        """.trimIndent()
        val system = dev.zerotermux.ssh.data.parseOsRelease(debian)
        assertEquals("debian", system?.id)
        assertEquals("Debian GNU/Linux 12 (bookworm)", system?.prettyName)
    }

    @Test
    fun `os-release parsing rejects files without both fields`() {
        assertNull(dev.zerotermux.ssh.data.parseOsRelease(""))
        assertNull(dev.zerotermux.ssh.data.parseOsRelease("ID=debian\n"))
        assertNull(dev.zerotermux.ssh.data.parseOsRelease("not a key=value file"))
        assertNull(dev.zerotermux.ssh.data.parseOsRelease("PRETTY_NAME=\"x\"\nID=\n"))
    }

    /** An exec command that writes [payload] to stdout and exits, for the os-release cap test. */
    private class FloodCommand(private val payload: ByteArray) : Command {
        private var output: OutputStream? = null
        private var exitCallback: ExitCallback? = null
        private val finished = AtomicBoolean(false)

        override fun setInputStream(input: InputStream) = Unit

        override fun setOutputStream(output: OutputStream) {
            this.output = output
        }

        override fun setErrorStream(err: OutputStream) = Unit

        override fun setExitCallback(callback: ExitCallback) {
            exitCallback = callback
        }

        override fun start(channel: ChannelSession, env: Environment) {
            val output = output
            thread(isDaemon = true, name = "flood-command") {
                try {
                    output?.write(payload)
                    output?.flush()
                } catch (_: Exception) {
                    // The channel went away; nothing left to report.
                }
                if (finished.compareAndSet(false, true)) exitCallback?.onExit(0)
            }
        }

        override fun destroy(channel: ChannelSession) = Unit
    }

    private class EchoShellFactory : ShellFactory {
        var command: EchoCommand? = null
            private set

        override fun createShell(channel: ChannelSession): Command =
            EchoCommand().also { command = it }
    }
}

private val EXIT_COMMAND = Regex("exit (\\d+)")
