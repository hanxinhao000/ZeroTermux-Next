package dev.zerotermux.sync.data

import dev.zerotermux.ssh.data.SshFileStore

/**
 * A [SyncFileStore] rooted at one directory on the SFTP server. The connection and the
 * underlying [SshFileStore] belong to the caller — the sync service closes the SSH session when
 * the run ends, which closes this store with it.
 */
internal class SftpSyncStore(
    private val files: SshFileStore,
    private val baseDirectory: String,
    private val onClose: suspend () -> Unit = {},
) : SyncFileStore {

    private fun path(obj: SyncObject): String = "$baseDirectory/${obj.fileName}"

    override suspend fun stat(obj: SyncObject): SyncFileStat? =
        files.stat(path(obj))?.let { SyncFileStat(it.size, it.modifiedAtMs) }

    override suspend fun read(obj: SyncObject): ByteArray? = files.read(path(obj))

    override suspend fun write(obj: SyncObject, data: ByteArray) = files.write(path(obj), data)

    override suspend fun makeDirectories() = files.makeDirectories(baseDirectory)

    override suspend fun close() = onClose()
}
