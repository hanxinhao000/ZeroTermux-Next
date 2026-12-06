package io.zerotermux.next.sync

import io.zerotermux.next.R
import io.zerotermux.next.ssh.SshAuthentication

internal enum class SyncMethod(val label: Int) {
    WebDav(R.string.sync_webdav),
    Workers(R.string.sync_workers),
    Sftp(R.string.sync_sftp),
}

internal data class SyncConfiguration(
    val method: SyncMethod,
    val address: String,
    val username: String = "",
    val directory: String = "",
    val port: Int = 22,
    val authentication: SshAuthentication = SshAuthentication(),
    /** Workers needs an API token. The prototype records only that one was entered, never the token itself. */
    val apiTokenSet: Boolean = false,
)
