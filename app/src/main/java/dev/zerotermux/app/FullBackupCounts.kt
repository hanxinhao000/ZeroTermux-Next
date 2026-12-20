package dev.zerotermux.app

import android.app.Application
import dev.zerotermux.environment.data.EnvironmentListing
import dev.zerotermux.fullbackup.FullBackupContents
import dev.zerotermux.plugins.data.PluginHosts
import dev.zerotermux.ssh.data.SshHostStore
import dev.zerotermux.ssh.data.SshKeyStore

/** The counts the confirmation dialog shows, read from the same live stores the pages read. */
internal object FullBackupCounts {
    /** Counts only; the caller fills in the size from its scan. */
    fun current(app: Application): FullBackupContents = FullBackupContents(
        environments = EnvironmentListing.backend(app).snapshot.value.environments.size,
        plugins = PluginHosts.store(app).plugins.value.size,
        sshHosts = SshHostStore.shared(app).hosts.value.size,
        sshKeys = SshKeyStore.shared(app).keys.value.size,
        bytes = 0,
    )
}
