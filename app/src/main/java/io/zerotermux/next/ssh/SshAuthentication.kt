package io.zerotermux.next.ssh

import io.zerotermux.next.R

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

internal enum class AuthStep { Passphrase, ConnectKey, Pin, Touch, Canceled, TimedOut }

internal fun SshAuthentication.initialStep(key: SshKey?): AuthStep? = when {
    method == SshAuthMethod.SecurityKey -> AuthStep.ConnectKey
    method == SshAuthMethod.Key && key?.passphrase == true -> AuthStep.Passphrase
    else -> null
}
