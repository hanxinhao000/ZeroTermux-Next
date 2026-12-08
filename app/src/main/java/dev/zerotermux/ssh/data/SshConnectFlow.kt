package dev.zerotermux.ssh.data

import dev.zerotermux.ssh.AuthStep
import dev.zerotermux.ssh.HostKey
import dev.zerotermux.ssh.HostQuestions
import dev.zerotermux.ssh.IdentityResult
import dev.zerotermux.ssh.SshAuthFlow
import dev.zerotermux.ssh.SshAuthState
import dev.zerotermux.ssh.SshConnectCallbacks
import dev.zerotermux.ssh.SshConnectException
import dev.zerotermux.ssh.SshHost
import dev.zerotermux.ssh.SshIdentity
import dev.zerotermux.ssh.SshKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The real connection attempt as an [SshAuthFlow]: [SshConnector.connect] runs in the
 * background and its callbacks become steps — the host key waits on [trustHostKey], a password,
 * key passphrase or keyboard-interactive round waits on the matching submit. When sign-in
 * succeeds the live connection goes to [onConnected] with the password it used (if any), so
 * the session can reconnect later without asking again; failures land on [AuthStep.Failed]
 * with the [SshConnectException.Kind] to show.
 *
 * [connect] is a parameter so tests can drive the callbacks without a server; production uses
 * [SshConnector.connect].
 */
internal class SshConnectFlow(
    private val host: SshHost,
    private val key: SshKey?,
    private val keyStore: SshKeyStore,
    private val scope: CoroutineScope,
    private val onTrustHostKey: (HostKey) -> Unit,
    private val onConnected: (SshClientSession, String?) -> Unit,
    /**
     * The host as stored now; a retry after trusting a key or editing the host must not
     * connect with the snapshot the attempt started with.
     */
    private val currentHost: () -> SshHost = { host },
    private val connect: suspend (SshHost, SshConnectCallbacks) -> SshClientSession =
        { h, callbacks -> SshConnector().connect(h, callbacks) },
) : SshAuthFlow {

    private val _state = MutableStateFlow(SshAuthState(AuthStep.Connecting))
    override val state: StateFlow<SshAuthState> = _state.asStateFlow()

    private var job: Job? = null
    /** Bumped by every restart so a cancelled attempt cannot overwrite the new one's state. */
    @Volatile private var attempt = 0
    @Volatile private var canceled = false

    // The connector's callbacks run on its IO dispatcher while the submit functions are called
    // from the UI thread; without volatile the waiting side can read a stale null and hang.
    @Volatile private var hostKeyDecision: CompletableDeferred<Boolean>? = null
    @Volatile private var secretDecision: CompletableDeferred<String?>? = null
    @Volatile private var answersDecision: CompletableDeferred<List<String>?>? = null

    private var lastQuestions: HostQuestions? = null
    private var passwordRounds = 0
    private var questionRounds = 0
    private var suppliedPassword: String? = null
    private var round = 0

    init {
        restart()
    }

    private fun emit(
        step: AuthStep,
        presented: HostKey? = null,
        questions: HostQuestions? = null,
        wrongSecret: Boolean = false,
        failure: SshConnectException.Kind? = null,
    ) {
        round++
        _state.value = SshAuthState(step, presented, questions, round, wrongSecret, failure)
    }

    private fun finish(step: AuthStep) {
        if (_state.value.succeeded) return
        round++
        _state.value = _state.value.copy(step = step, round = round)
    }

    private fun succeed() {
        if (_state.value.succeeded) return
        round++
        _state.value = _state.value.copy(succeeded = true, round = round)
    }

    private fun restart() {
        job?.cancel()
        attempt++
        canceled = false
        passwordRounds = 0
        questionRounds = 0
        suppliedPassword = null
        emit(AuthStep.Connecting)
        val mine = attempt
        job = scope.launch { run(mine) }
    }

    private suspend fun run(mine: Int) {
        val callbacks = object : SshConnectCallbacks {
            override suspend fun confirmHostKey(presented: HostKey, known: HostKey?): Boolean {
                // The connector only asks on a mismatch; a matching stored key is trusted
                // without a prompt even if a caller reaches this directly.
                if (known != null && known.fingerprint == presented.fingerprint) return true
                // The deferred exists before the emission so an answer that lands in the
                // same instant cannot slip between them.
                val decision = CompletableDeferred<Boolean>().also { hostKeyDecision = it }
                emit(
                    if (known == null) AuthStep.HostKeyNew else AuthStep.HostKeyChanged,
                    presented = presented,
                )
                val accepted = decision.await()
                hostKeyDecision = null
                if (!accepted) return false
                onTrustHostKey(presented)
                emit(AuthStep.SigningIn)
                return true
            }

            override suspend fun password(): String? {
                passwordRounds++
                val decision = CompletableDeferred<String?>().also { secretDecision = it }
                emit(AuthStep.Password, wrongSecret = passwordRounds > 1)
                val answer = decision.await()
                secretDecision = null
                if (answer != null) suppliedPassword = answer
                return answer
            }

            override suspend fun identity(): SshIdentity? {
                val signingKey = key ?: return null
                // Security keys cannot produce an SshIdentity yet; the key store would answer
                // Unsupported for them anyway, so skip the round trip.
                if (signingKey.type.securityKey) return null
                // A key the store already unlocked signs without asking; only a locked
                // passphrase key prompts, and only its WrongPassphrase reaches the loop.
                when (val cached = keyStore.identity(signingKey.id, null)) {
                    is IdentityResult.Ready -> return cached.identity
                    IdentityResult.WrongPassphrase -> Unit
                    else -> return null
                }
                var wrong = false
                while (true) {
                    val decision = CompletableDeferred<String?>().also { secretDecision = it }
                    emit(AuthStep.Passphrase, wrongSecret = wrong)
                    val passphrase = decision.await()
                    secretDecision = null
                    val result = passphrase?.let { keyStore.identity(signingKey.id, it) } ?: return null
                    when (result) {
                        is IdentityResult.Ready -> return result.identity
                        // The mark stays on while the next passphrase is awaited.
                        IdentityResult.WrongPassphrase -> wrong = true
                        else -> return null
                    }
                }
            }

            override suspend fun questions(asked: HostQuestions): List<String>? {
                questionRounds++
                // The server re-asks an identical round after rejecting the answers; a
                // different round is its next legitimate prompt, not a rejection.
                val rejected = questionRounds > 1 && asked == lastQuestions
                lastQuestions = asked
                val decision = CompletableDeferred<List<String>?>().also { answersDecision = it }
                emit(AuthStep.Questions, questions = asked, wrongSecret = rejected)
                val answers = decision.await()
                answersDecision = null
                return answers
            }
        }

        try {
            val session = connect(currentHost(), callbacks)
            if (mine != attempt || canceled) {
                // This attempt was superseded or cancelled; its connection has nothing to
                // belong to, and the job may already be cancelled, so the disconnect must
                // not be either.
                withContext(NonCancellable) { session.disconnect() }
                return
            }
            onConnected(session, suppliedPassword)
            succeed()
        } catch (e: CancellationException) {
            if (mine == attempt) finish(AuthStep.Canceled)
        } catch (e: SshConnectException) {
            if (mine != attempt) return
            if (canceled) finish(AuthStep.Canceled) else emit(AuthStep.Failed, failure = e.kind)
        } catch (e: Exception) {
            if (mine != attempt) return
            if (canceled) finish(AuthStep.Canceled)
            else emit(AuthStep.Failed, failure = SshConnectException.Kind.Connect)
        }
    }

    override fun trustHostKey() {
        hostKeyDecision?.complete(true)
    }

    override fun submitSecret(secret: String) {
        secretDecision?.complete(secret)
    }

    override fun submitAnswers(answers: List<String>) {
        answersDecision?.complete(answers)
    }

    override fun cancel() {
        val current = _state.value
        if (current.succeeded || current.step == AuthStep.Canceled || current.step == AuthStep.TimedOut ||
            current.step == AuthStep.Failed
        ) {
            return
        }
        canceled = true
        job?.cancel()
    }

    override fun retry() {
        val step = _state.value.step
        if (_state.value.succeeded ||
            (step != AuthStep.Canceled && step != AuthStep.TimedOut && step != AuthStep.Failed)
        ) {
            return
        }
        restart()
    }
}
