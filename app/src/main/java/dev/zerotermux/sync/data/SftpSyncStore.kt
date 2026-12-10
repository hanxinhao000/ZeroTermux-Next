package dev.zerotermux.sync.data

import dev.zerotermux.ssh.data.SshClientSession
import dev.zerotermux.ssh.data.SshFileStore
import dev.zerotermux.sync.SyncFailure
import java.security.MessageDigest
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

internal suspend fun openSyncSftpStore(session: SshClientSession, directory: String): SyncFileStore {
    try {
        val files = session.openSftp()
        val path = directory.trim()
        val base = if (path.startsWith('/')) path else {
            val home = files.realpath(".")
            if (path.isEmpty()) home else "${home.trimEnd('/')}/$path"
        }
        return SftpSyncStore(files, base.trimEnd('/').ifEmpty { "/" }) {
            withContext(NonCancellable) { session.disconnect() }
        }
    } catch (e: Throwable) {
        try {
            withContext(NonCancellable) { session.disconnect() }
        } catch (cleanup: Throwable) {
            if (cleanup !== e) e.addSuppressed(cleanup)
        }
        throw e
    }
}

/**
 * A [SyncFileStore] rooted at one directory on the SFTP server. The connection and the
 * underlying [SshFileStore] belong to the caller — the sync service closes the SSH session when
 * the run ends, which closes this store with it.
 *
 * SFTP has no conditional-write request, so [write] approximates one: the new content lands in
 * a unique sibling file first, the target is re-read and its content hash compared with the
 * version token the earlier [read] returned, and only then does `rename` replace it. A remote
 * that moved in between fails as [SyncFailure.RemoteChanged] and the temp file is removed.
 * The residual race — another writer landing between the re-check and the rename — cannot be
 * closed without server support; it is the narrowest window this transport allows.
 */
internal class SftpSyncStore(
    private val files: SshFileStore,
    private val baseDirectory: String,
    private val onClose: suspend () -> Unit = {},
) : SyncFileStore {

    private fun path(obj: SyncObject): String = "${baseDirectory.trimEnd('/')}/${obj.fileName}"

    override suspend fun stat(obj: SyncObject): SyncFileStat? =
        files.stat(path(obj))?.let { SyncFileStat(it.size, it.modifiedAtMs) }

    override suspend fun read(obj: SyncObject): SyncFileRead? =
        files.read(path(obj))?.let { SyncFileRead(it, fingerprint(it)) }

    override suspend fun write(obj: SyncObject, data: ByteArray, expect: SyncExpectation) {
        val target = path(obj)
        val temporary = "$target.ztmp-${System.nanoTime().toString(16)}"
        files.write(temporary, data)
        try {
            when (expect) {
                is SyncExpectation.Absent -> {
                    if (files.stat(target) != null) {
                        throw SyncException(SyncFailure.RemoteChanged, "the remote object appeared")
                    }
                }
                is SyncExpectation.Match -> {
                    val version = expect.version
                        ?: throw SyncException(SyncFailure.Unsupported, "the server cannot version the object")
                    val current = files.read(target)?.let { fingerprint(it) }
                    if (current != version) {
                        throw SyncException(SyncFailure.RemoteChanged, "the remote object changed")
                    }
                }
            }
            files.rename(temporary, target)
        } catch (e: Throwable) {
            runCatching { files.remove(temporary) }
            throw e
        }
    }

    override suspend fun makeDirectories() = files.makeDirectories(baseDirectory)

    override suspend fun close() = onClose()

    private fun fingerprint(data: ByteArray): String =
        MessageDigest.getInstance("SHA-256")
            .digest(data)
            .joinToString("") { "%02x".format(it) }
}
