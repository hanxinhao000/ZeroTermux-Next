package io.zerotermux.next.ssh

import io.zerotermux.next.environment.Distribution

internal data class SshHost(
    val id: String,
    val name: String,
    val address: String,
    val username: String,
    val port: Int,
    val authentication: SshAuthentication = SshAuthentication(),
    /** Read from the host's /etc/os-release on the first successful connection. */
    val system: RemoteSystem? = null,
    val lastConnectedAt: Long? = null,
)

/** `ID` and `PRETTY_NAME` from os-release. */
internal data class RemoteSystem(val id: String, val prettyName: String) {
    /** Distributions with a bundled logo; anything else shows the generic server icon. */
    val distribution: Distribution? get() = when (id) {
        "debian", "raspbian" -> Distribution.Debian
        "ubuntu" -> Distribution.Ubuntu
        "alpine" -> Distribution.Alpine
        else -> null
    }
}

internal data class SshHostDraft(
    val name: String,
    val address: String,
    val username: String,
    val port: Int,
    val authentication: SshAuthentication,
)

internal data class SshPreviewSession(
    val id: String,
    val hostId: String,
    val number: Int,
    val openedAt: Long = System.currentTimeMillis(),
)

internal data class SshPreviewState(
    val hosts: List<SshHost>,
    val sessions: List<SshPreviewSession> = emptyList(),
)
