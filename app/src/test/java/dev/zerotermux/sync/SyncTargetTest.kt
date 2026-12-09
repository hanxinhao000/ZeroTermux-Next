package dev.zerotermux.sync

import dev.zerotermux.ssh.SshAuthMethod
import dev.zerotermux.ssh.SshAuthentication
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/**
 * The baseline's per-target key: which fields of a [SyncConfiguration] identify the remote
 * collection, and which spellings of the same collection collapse into one key.
 */
class SyncTargetTest {

    private fun webdav(address: String, username: String = "", directory: String = "") =
        SyncConfiguration(SyncMethod.WebDav, address, username, directory)

    private fun sftp(
        host: String = "sftp.example.com",
        port: Int = 22,
        user: String = "u",
        directory: String = "sync",
        auth: SshAuthentication = SshAuthentication(SshAuthMethod.Key, "key-1"),
    ) = SyncConfiguration(SyncMethod.Sftp, host, user, directory, port, auth)

    @Test
    fun `http targets key on the normalized address only`() {
        val base = webdav("https://dav.example.com/sync")
        // The WebDAV username and the unused directory field are not part of the identity.
        assertEquals(
            base.targetKey(),
            webdav("https://dav.example.com/sync", "alice", "/other").targetKey(),
        )
        assertNotEquals(base.targetKey(), webdav("https://dav.example.com/other").targetKey())
        assertNotEquals(base.targetKey(), webdav("https://other.example.com/sync").targetKey())
        // The method is part of the identity even at the same address.
        assertNotEquals(
            base.targetKey(),
            SyncConfiguration(SyncMethod.Workers, "https://dav.example.com/sync").targetKey(),
        )
    }

    @Test
    fun `sftp targets key on host port user and directory`() {
        val base = sftp()
        // Rotating the sign-in method or key does not move the files.
        assertEquals(
            base.targetKey(),
            sftp(auth = SshAuthentication(SshAuthMethod.Password)).targetKey(),
        )
        assertNotEquals(base.targetKey(), sftp(host = "other.example.com").targetKey())
        assertNotEquals(base.targetKey(), sftp(port = 2222).targetKey())
        assertNotEquals(base.targetKey(), sftp(user = "v").targetKey())
        assertNotEquals(base.targetKey(), sftp(directory = "other").targetKey())
    }

    @Test
    fun `spellings of the same collection share a key`() {
        assertEquals(
            webdav("https://DAV.example.com:443/sync/").targetKey(),
            webdav("https://dav.example.com/sync").targetKey(),
        )
        assertEquals(sftp(directory = "sync/").targetKey(), sftp(directory = "sync").targetKey())
        // The empty directory is the login home; "/" is the filesystem root.
        assertNotEquals(sftp(directory = "").targetKey(), sftp(directory = "/").targetKey())
    }
}
