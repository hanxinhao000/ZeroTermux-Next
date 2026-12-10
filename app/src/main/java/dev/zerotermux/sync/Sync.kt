package dev.zerotermux.sync

import dev.zerotermux.R
import dev.zerotermux.ssh.HostKey
import dev.zerotermux.ssh.SshAuthentication

internal enum class SyncMethod(val label: Int) {
    WebDav(R.string.sync_webdav),
    Workers(R.string.sync_workers),
    Sftp(R.string.sync_sftp),
}

/**
 * Where and how to reach the sync destination. Secrets never live here: the WebDAV password and
 * the Workers token sit in `SyncSecrets`, sealed like SSH private keys. [hostKey] is the SFTP
 * host key the user already trusted; it is cleared when the endpoint changes.
 */
internal data class SyncConfiguration(
    val method: SyncMethod,
    val address: String,
    val username: String = "",
    val directory: String = "",
    val port: Int = 22,
    val authentication: SshAuthentication = SshAuthentication(),
    val hostKey: HostKey? = null,
)

/** Deploy to Cloudflare link for the bundled sync Worker in tools/sync-worker on main. */
internal const val WORKERS_DEPLOY_URL =
    "https://deploy.workers.cloudflare.com/?url=https://github.com/hanxinhao000/ZeroTermux-Next/tree/main/tools/sync-worker"

/**
 * The shortest passphrase a new key-sync passphrase may be, in characters. The synced
 * private keys leave the device sealed by it, so a guessable one would expose them; only
 * new passphrases are held to it, so one set before the rule still opens the keys.
 */
internal const val SYNC_PASSPHRASE_MIN_LENGTH = 8

/** Counts characters as a person sees them typed: an emoji is one, not two UTF-16 units. */
internal fun syncPassphraseLongEnough(passphrase: String): Boolean =
    passphrase.codePointCount(0, passphrase.length) >= SYNC_PASSPHRASE_MIN_LENGTH
