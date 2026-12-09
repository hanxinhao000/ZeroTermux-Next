package dev.zerotermux.sync

import dev.zerotermux.ssh.HostKey
import dev.zerotermux.ssh.SshAuthMethod
import dev.zerotermux.ssh.SshAuthentication
import dev.zerotermux.ssh.SshKey
import dev.zerotermux.ssh.SshKeyOrigin
import dev.zerotermux.ssh.SshKeyType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The automatic sync's pure decisions: when a foreground return may start a run, what the run
 * does with a newer remote, and which SFTP configurations can never finish without a person.
 */
class AutoSyncTest {

    private val now = 1_800_000_000_000L

    // ---- due: all conditions must hold ----

    @Test
    fun `due requires every condition`() {
        fun due(
            enabled: Boolean = true,
            configured: Boolean = true,
            foregrounded: Boolean = true,
            at: Long = now,
            lastSuccessAt: Long = now - AutoSync.INTERVAL_MS - 1,
            configChanged: Boolean = true,
        ) = AutoSync.due(enabled, configured, foregrounded, at, lastSuccessAt, configChanged)

        assertTrue(due())
        // Each condition failing on its own is enough to skip the run.
        assertFalse(due(enabled = false))
        assertFalse(due(configured = false))
        assertFalse(due(foregrounded = false))
        assertFalse(due(configChanged = false))
        assertFalse(due(lastSuccessAt = now)) // the last answer is fresh
        assertFalse(due(at = now - AutoSync.INTERVAL_MS)) // under the interval
    }

    @Test
    fun `the interval is strict`() {
        fun dueAt(lastSuccessAt: Long) = AutoSync.due(
            enabled = true, configured = true, returnedToForeground = true,
            now = now, lastSuccessAt = lastSuccessAt, configChanged = true,
        )
        assertFalse(dueAt(now - AutoSync.INTERVAL_MS))
        assertTrue(dueAt(now - AutoSync.INTERVAL_MS - 1))
        // Never synced counts as infinitely old.
        assertTrue(dueAt(0L))
        // A clock that moved backwards is not "over 24 hours".
        assertFalse(dueAt(now + 1))
    }

    // ---- action: upload only while the remote still matches the baseline ----

    @Test
    fun `a changed remote is reported instead of uploaded over`() {
        // Local unchanged: nothing to do no matter what the remote did.
        assertEquals(AutoSync.Action.UpToDate, AutoSync.action(localChanged = false, remoteChanged = false, conflicts = false))
        assertEquals(AutoSync.Action.UpToDate, AutoSync.action(localChanged = false, remoteChanged = true, conflicts = true))
        // Remote untouched since the baseline: the local change uploads.
        assertEquals(AutoSync.Action.Upload, AutoSync.action(localChanged = true, remoteChanged = false, conflicts = false))
        // Remote moved too: report it, never overwrite automatically.
        assertEquals(AutoSync.Action.RemoteNewer, AutoSync.action(localChanged = true, remoteChanged = true, conflicts = false))
        assertEquals(AutoSync.Action.Conflicts, AutoSync.action(localChanged = true, remoteChanged = true, conflicts = true))
    }

    // ---- sftpNeedsInput: anything that would prompt ends the run ----

    private fun sftpConfig(
        method: SshAuthMethod = SshAuthMethod.Key,
        keyId: String? = "key-1",
        hostKey: HostKey? = HostKey("ED25519", "SHA256:abc"),
    ) = SyncConfiguration(
        method = SyncMethod.Sftp,
        address = "sftp.example.com",
        username = "u",
        authentication = SshAuthentication(method, keyId),
        hostKey = hostKey,
    )

    private fun sshKey(
        type: SshKeyType = SshKeyType.Ed25519,
        passphrase: Boolean = false,
    ) = SshKey(
        id = "key-1", name = "k", type = type, origin = SshKeyOrigin.Imported,
        passphrase = passphrase, pin = false, createdAt = 0L, blob = "blob",
    )

    @Test
    fun `sftp configs needing a prompt are detected`() {
        // First contact has no trusted host key yet.
        assertTrue(AutoSync.sftpNeedsInput(sftpConfig(hostKey = null), sshKey()))
        // Password and security-key sign-in always ask.
        assertTrue(AutoSync.sftpNeedsInput(sftpConfig(method = SshAuthMethod.Password, keyId = null), null))
        assertTrue(AutoSync.sftpNeedsInput(sftpConfig(method = SshAuthMethod.SecurityKey), sshKey(type = SshKeyType.Ed25519Sk)))
        // Key sign-in asks when the key is gone, passphrase-protected or a security key.
        assertTrue(AutoSync.sftpNeedsInput(sftpConfig(keyId = null), null))
        assertTrue(AutoSync.sftpNeedsInput(sftpConfig(), null))
        assertTrue(AutoSync.sftpNeedsInput(sftpConfig(), sshKey(passphrase = true)))
        assertTrue(AutoSync.sftpNeedsInput(sftpConfig(), sshKey(type = SshKeyType.Ed25519Sk)))
    }

    @Test
    fun `a plain stored key signs without input`() {
        assertFalse(AutoSync.sftpNeedsInput(sftpConfig(), sshKey()))
        assertFalse(AutoSync.sftpNeedsInput(sftpConfig(method = SshAuthMethod.Key, keyId = "key-1"), sshKey()))
    }

    @Test
    fun `non-sftp methods never need sftp input`() {
        val webdav = SyncConfiguration(SyncMethod.WebDav, "https://dav.example.com")
        assertFalse(AutoSync.sftpNeedsInput(webdav, null))
    }
}
