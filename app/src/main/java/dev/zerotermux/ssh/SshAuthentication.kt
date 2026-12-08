package dev.zerotermux.ssh

import dev.zerotermux.R

internal enum class SshAuthMethod(val label: Int, val shortLabel: Int) {
    Password(R.string.ssh_auth_password, R.string.ssh_auth_password),
    Key(R.string.ssh_auth_key, R.string.ssh_auth_key),
    SecurityKey(R.string.ssh_auth_fido, R.string.ssh_auth_security_key),
}

internal data class SshAuthentication(
    val method: SshAuthMethod = SshAuthMethod.Password,
    /** The [SshKey] used for key and security-key sign-in. */
    val keyId: String? = null,
) {
    val isReady: Boolean get() = method == SshAuthMethod.Password || keyId != null
}

internal fun readSshAuthentication(methodName: String?, keyId: String?): SshAuthentication =
    SshAuthentication(
        method = SshAuthMethod.entries.firstOrNull { it.name == methodName } ?: SshAuthMethod.Password,
        keyId = keyId?.takeIf { it.isNotEmpty() },
    )

/**
 * The steps of connecting, in order: reaching the host and checking its host key, signing in with
 * the chosen method (a password, a passphrase for a protected key, or the security key's insert,
 * PIN and touch), then any questions the host asks before it opens the session. [Failed] ends an
 * attempt that could not finish; [Canceled] and [TimedOut] end one the person or the clock ended.
 */
internal enum class AuthStep {
    Connecting, HostKeyNew, HostKeyChanged, Password, Passphrase, ConnectKey, Pin, Touch, SigningIn, Questions,
    Canceled, TimedOut, Failed,
}

internal fun SshAuthentication.initialStep(key: SshKey?): AuthStep? = when {
    method == SshAuthMethod.SecurityKey -> AuthStep.ConnectKey
    method == SshAuthMethod.Key && key?.passphrase == true -> AuthStep.Passphrase
    else -> null
}

/**
 * The methods an authentication picker offers. Security-key sign-in has no real backend yet —
 * only the mock can run it — so it is offered only where the mock applies; a saved selection
 * stays listed so it remains visible and can be changed away from.
 */
internal fun offeredAuthMethods(securityKeyAuth: Boolean, current: SshAuthMethod): List<SshAuthMethod> =
    SshAuthMethod.entries.filter { it != SshAuthMethod.SecurityKey || securityKeyAuth || it == current }

/** How long a waiting step gives the person to connect or touch the key. */
internal const val SECURITY_KEY_TIMEOUT_MS = 30_000L
