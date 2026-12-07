package io.zerotermux.next.ssh

import kotlinx.coroutines.flow.StateFlow

/**
 * Where one connection attempt stands, as the dialog renders it. [presented] carries the host
 * key while the person decides it; [questions] carries the server's keyboard-interactive round
 * while its answers are awaited; [round] changes on every emission so transient input (typed
 * secrets, answers, the checking spinner) resets; [wrongSecret] marks the last entry as
 * rejected; [failure] says why an [AuthStep.Failed] happened; [succeeded] ends the dialog and
 * opens the session.
 */
internal data class SshAuthState(
    val step: AuthStep,
    val presented: HostKey? = null,
    val questions: HostQuestions? = null,
    val round: Int = 0,
    val wrongSecret: Boolean = false,
    val failure: SshConnectException.Kind? = null,
    val succeeded: Boolean = false,
)

/**
 * One connection attempt driven by events instead of the dialog's timers: the backend reports
 * each step through [state] and the dialog answers through the submit functions, so the same
 * interface serves the real connector and the prototype's mock. [cancel] ends the attempt;
 * [retry] starts a finished one (canceled, timed out or failed) over from
 * [AuthStep.Connecting]. Accepting a presented host key also persists it, so the next
 * connection presents it as already trusted.
 */
internal interface SshAuthFlow {
    val state: StateFlow<SshAuthState>

    /** The person accepted the presented host key: trust it and carry on signing in. */
    fun trustHostKey()

    /** Answers the pending secret prompt: the account password, a key passphrase or a PIN. */
    fun submitSecret(secret: String)

    /** Answers the pending keyboard-interactive round, one answer per prompt. */
    fun submitAnswers(answers: List<String>)

    /** Ends the attempt; the state lands on [AuthStep.Canceled] unless it already finished. */
    fun cancel()

    /** Restarts a finished attempt from [AuthStep.Connecting]. */
    fun retry()
}
