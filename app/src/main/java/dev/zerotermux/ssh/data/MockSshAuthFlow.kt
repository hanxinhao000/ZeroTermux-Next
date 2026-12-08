package dev.zerotermux.ssh.data

import dev.zerotermux.ssh.AuthStep
import dev.zerotermux.ssh.HostKey
import dev.zerotermux.ssh.HostQuestions
import dev.zerotermux.ssh.SECURITY_KEY_TIMEOUT_MS
import dev.zerotermux.ssh.SshAuthFlow
import dev.zerotermux.ssh.SshAuthState
import dev.zerotermux.ssh.SshAuthenticator
import dev.zerotermux.ssh.SshHost
import dev.zerotermux.ssh.SshKey
import dev.zerotermux.ssh.initialStep
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The prototype's connection attempt as an [SshAuthFlow]: the same step order the dialog used
 * to drive itself through [SshAuthenticator], with its timings — the half-second checks, the
 * security-key waits and their 30-second timeout — now owned here so every state the debug
 * page's switches produce stays reachable.
 */
internal class MockSshAuthFlow(
    private var host: SshHost,
    private val key: SshKey?,
    private val authenticator: SshAuthenticator,
    private val scope: CoroutineScope,
    private val onTrustHostKey: (HostKey) -> Unit,
    /** The host as the backend stores it now, so a retry sees a trusted key or an edit. */
    private val currentHost: () -> SshHost = { host },
) : SshAuthFlow {

    private val _state = MutableStateFlow(SshAuthState(AuthStep.Connecting))
    override val state: StateFlow<SshAuthState> = _state.asStateFlow()

    private var job: Job? = null
    /** Bumped by every restart so a cancelled attempt cannot overwrite the new one's state. */
    private var attempt = 0
    private var canceled = false

    private var hostKeyDecision: CompletableDeferred<Boolean>? = null
    private var secretDecision: CompletableDeferred<String?>? = null
    private var answersDecision: CompletableDeferred<List<String>?>? = null

    private var questions: HostQuestions? = null
    private var round = 0

    init {
        restart()
    }

    private fun emit(step: AuthStep, presented: HostKey? = null, wrongSecret: Boolean = false) {
        round++
        _state.value = SshAuthState(
            step = step,
            presented = presented,
            questions = questions.takeIf { step == AuthStep.Questions },
            round = round,
            wrongSecret = wrongSecret,
        )
    }

    private fun finish(step: AuthStep, mine: Int) {
        if (mine != attempt || _state.value.succeeded) return
        round++
        _state.value = _state.value.copy(step = step, round = round)
    }

    private fun succeed(mine: Int) {
        if (mine != attempt || _state.value.succeeded) return
        round++
        _state.value = _state.value.copy(succeeded = true, round = round)
    }

    private fun restart() {
        job?.cancel()
        attempt++
        canceled = false
        questions = null
        host = currentHost()
        emit(AuthStep.Connecting)
        val mine = attempt
        job = scope.launch { run(mine) }
    }

    private suspend fun run(mine: Int) {
        try {
            val offered = authenticator.hostKey(host)
            when (val known = host.hostKey) {
                null -> if (awaitHostKey(AuthStep.HostKeyNew, offered)) signIn(mine)
                offered -> signIn(mine)
                else -> if (awaitHostKey(AuthStep.HostKeyChanged, offered)) signIn(mine)
            }
        } catch (e: CancellationException) {
            finish(AuthStep.Canceled, mine)
        }
    }

    /**
     * Shows the host-key step and waits for [trustHostKey]. The deferred exists before the
     * emission so an answer that lands in the same instant cannot slip between them.
     */
    private suspend fun awaitHostKey(step: AuthStep, offered: HostKey): Boolean {
        val decision = CompletableDeferred<Boolean>().also { hostKeyDecision = it }
        emit(step, presented = offered)
        val accepted = decision.await()
        hostKeyDecision = null
        if (accepted) onTrustHostKey(offered)
        return accepted
    }

    private suspend fun signIn(mine: Int) {
        when (host.authentication.initialStep(key) ?: AuthStep.SigningIn) {
            AuthStep.Passphrase -> {
                val signingKey = key ?: return finish(AuthStep.Canceled, mine)
                var wrong = false
                while (true) {
                    val secret = promptSecret(AuthStep.Passphrase, wrong, mine) ?: return
                    if (authenticator.checkPassphrase(signingKey, secret)) break
                    wrong = true
                }
                emit(AuthStep.SigningIn)
                askQuestions(mine)
            }
            AuthStep.ConnectKey -> {
                emit(AuthStep.ConnectKey)
                if (withTimeoutOrNull(SECURITY_KEY_TIMEOUT_MS) { authenticator.keyConnected() } == null) {
                    emit(AuthStep.TimedOut)
                    return
                }
                if (key?.pin == true) {
                    val signingKey = key ?: return finish(AuthStep.Canceled, mine)
                    var wrong = false
                    while (true) {
                        val pin = promptSecret(AuthStep.Pin, wrong, mine) ?: return
                        if (pin.length >= 4 && authenticator.checkPin(signingKey, pin)) break
                        wrong = true
                    }
                }
                emit(AuthStep.Touch)
                if (withTimeoutOrNull(SECURITY_KEY_TIMEOUT_MS) { authenticator.keyTouched() } == null) {
                    emit(AuthStep.TimedOut)
                    return
                }
                emit(AuthStep.SigningIn)
                askQuestions(mine)
            }
            else -> askQuestions(mine)
        }
    }

    private suspend fun askQuestions(mine: Int) {
        emit(AuthStep.SigningIn)
        val asked = authenticator.questions(host)
        if (asked == null) {
            succeed(mine)
            return
        }
        questions = asked
        var wrong = false
        while (true) {
            val answers = promptAnswers(wrong, mine) ?: return
            if (authenticator.checkAnswers(host, answers)) {
                succeed(mine)
                return
            }
            wrong = true
        }
    }

    /** Emits the secret step and waits for its answer; the deferred precedes the emission. */
    private suspend fun promptSecret(step: AuthStep, wrongSecret: Boolean, mine: Int): String? {
        val decision = CompletableDeferred<String?>().also { secretDecision = it }
        emit(step, wrongSecret = wrongSecret)
        val answer = decision.await()
        secretDecision = null
        return answer?.takeIf { mine == attempt && !canceled }
    }

    /** Emits the questions step and waits for its answers; the deferred precedes the emission. */
    private suspend fun promptAnswers(wrongSecret: Boolean, mine: Int): List<String>? {
        val decision = CompletableDeferred<List<String>?>().also { answersDecision = it }
        emit(AuthStep.Questions, wrongSecret = wrongSecret)
        val answers = decision.await()
        answersDecision = null
        return answers?.takeIf { mine == attempt && !canceled }
    }

    override fun trustHostKey() {
        hostKeyDecision?.complete(true)
    }

    override fun submitSecret(secret: String) {
        secretDecision?.complete(secret)
    }

    /** The mock has one key and no fallback order; declining its passphrase ends the attempt. */
    override fun skipSecret() {
        cancel()
    }

    override fun submitAnswers(answers: List<String>) {
        answersDecision?.complete(answers)
    }

    override fun cancel() {
        val current = _state.value
        if (current.succeeded || current.step == AuthStep.Canceled || current.step == AuthStep.TimedOut) {
            return
        }
        canceled = true
        job?.cancel()
    }

    override fun retry() {
        val step = _state.value.step
        if (_state.value.succeeded ||
            (step != AuthStep.Canceled && step != AuthStep.TimedOut)
        ) {
            return
        }
        restart()
    }
}
