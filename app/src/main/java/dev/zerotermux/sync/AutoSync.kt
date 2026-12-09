package dev.zerotermux.sync

import dev.zerotermux.ssh.SshAuthMethod
import dev.zerotermux.ssh.SshKey

/**
 * The automatic sync's decisions as pure functions, so the rules are unit-testable without a
 * device. An automatic run only ever uploads `config.json`: it triggers on a return to the
 * foreground, never on a timer, and only while all of [due]'s conditions hold.
 */
internal object AutoSync {
    /** The minimum age of the last successful sync before another automatic run may start. */
    const val INTERVAL_MS = 24L * 60 * 60 * 1000

    /**
     * Whether a return to the foreground may start an automatic run: the toggle is on, a
     * destination is saved, the last successful sync is older than [INTERVAL_MS] and the local
     * configuration changed since it. All must hold; there is no background timer.
     */
    fun due(
        enabled: Boolean,
        configured: Boolean,
        returnedToForeground: Boolean,
        now: Long,
        lastSuccessAt: Long,
        configChanged: Boolean,
    ): Boolean = enabled && configured && returnedToForeground && configChanged &&
        now - lastSuccessAt > INTERVAL_MS

    /** What an automatic run concludes once both sides were compared with the baseline. */
    enum class Action { Upload, UpToDate, RemoteNewer, Conflicts }

    /**
     * Automatic runs only upload, and only while the remote still matches the baseline: a
     * remote that changed since the last exchange is reported — as plain newer content when
     * the merge finds no conflicts, as conflicts awaiting a choice otherwise — and never
     * downloaded or overwritten automatically.
     */
    fun action(localChanged: Boolean, remoteChanged: Boolean, conflicts: Boolean): Action =
        when {
            !localChanged -> Action.UpToDate
            !remoteChanged -> Action.Upload
            conflicts -> Action.Conflicts
            else -> Action.RemoteNewer
        }

    /**
     * Whether an SFTP sync of [config] would need the person — an untrusted or missing host
     * key, a password, a key passphrase, a security key or keyboard-interactive answers. [key]
     * is the resolved [SshKey] for the configured key id, null when it is unset or deleted.
     * Automatic runs decline every prompt, so such a configuration ends as
     * [SyncFailure.NeedsInput] instead of opening a dialog.
     */
    fun sftpNeedsInput(config: SyncConfiguration, key: SshKey?): Boolean {
        if (config.method != SyncMethod.Sftp) return false
        if (config.hostKey == null) return true
        return when (config.authentication.method) {
            SshAuthMethod.Password -> true
            SshAuthMethod.SecurityKey -> true
            SshAuthMethod.Key -> key == null || key.passphrase || key.type.securityKey
        }
    }
}
