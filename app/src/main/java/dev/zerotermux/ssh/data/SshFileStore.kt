package dev.zerotermux.ssh.data

import dev.zerotermux.ssh.SshConnectException
import org.connectbot.sshlib.SftpAttributes
import org.connectbot.sshlib.SftpClient
import org.connectbot.sshlib.SftpFileHandle
import org.connectbot.sshlib.SftpOpenFlag
import org.connectbot.sshlib.SftpResult
import org.connectbot.sshlib.SftpStatusCode

/** What [SshFileStore.stat] reports: the file's size and modification time in epoch millis. */
internal data class SshFileInfo(val size: Long, val modifiedAtMs: Long)

/**
 * The file operations SFTP sync needs, kept free of cbssh types so `sync/data` can use them.
 * Paths are absolute on the server; [makeDirectories] creates every missing level of one.
 */
internal interface SshFileStore {
    /** Attributes of [path], or null when nothing exists there. */
    suspend fun stat(path: String): SshFileInfo?

    /** The whole content of [path], or null when nothing exists there. */
    suspend fun read(path: String): ByteArray?

    /** Replaces [path] with [data], creating it when missing. */
    suspend fun write(path: String, data: ByteArray)

    /** Creates [path] and any missing parents; an existing directory is fine. */
    suspend fun makeDirectories(path: String)

    /** Moves [path] to [target], replacing an existing file there when the server allows it. */
    suspend fun rename(path: String, target: String)

    /** Deletes the file at [path]; a missing file is not an error. */
    suspend fun remove(path: String)

    /** The canonical absolute form of [path]; "." resolves to the sign-in's home directory. */
    suspend fun realpath(path: String): String
}

/**
 * [SshFileStore] over cbssh's [SftpClient]. Server-side status errors map onto
 * [SshConnectException] kinds the callers already translate: a refused permission reads as an
 * auth failure, everything else the server or the wire reports as a connect-level failure.
 */
internal class SftpClientStore(private val sftp: SftpClient) : SshFileStore {

    override suspend fun stat(path: String): SshFileInfo? {
        val attrs = when (val result = sftp.stat(path)) {
            is SftpResult.Success -> result.value
            is SftpResult.ServerError -> {
                if (result.statusCode == SftpStatusCode.NO_SUCH_FILE) return null
                throw result.toConnectException()
            }
            is SftpResult.ProtocolError -> throw SshConnectException(
                SshConnectException.Kind.Connect, result.message,
            )
            is SftpResult.IoError -> throw SshConnectException(
                SshConnectException.Kind.Connect,
                result.cause.message ?: "the SFTP connection failed",
                result.cause,
            )
        }
        return SshFileInfo(attrs.size ?: 0L, (attrs.mtime ?: 0) * 1000L)
    }

    override suspend fun read(path: String): ByteArray? {
        val handle = open(path, SftpOpenFlag.READ) ?: return null
        try {
            val out = java.io.ByteArrayOutputStream()
            var offset = 0L
            while (true) {
                val chunk = when (val result = sftp.read(handle, offset, READ_CHUNK)) {
                    is SftpResult.Success -> result.value
                    is SftpResult.ServerError -> throw result.toConnectException()
                    is SftpResult.ProtocolError -> throw SshConnectException(
                        SshConnectException.Kind.Connect, result.message,
                    )
                    is SftpResult.IoError -> throw SshConnectException(
                        SshConnectException.Kind.Connect,
                        result.cause.message ?: "the SFTP connection failed",
                        result.cause,
                    )
                } ?: break
                if (chunk.isEmpty()) break
                out.write(chunk)
                offset += chunk.size
            }
            return out.toByteArray()
        } finally {
            sftp.close(handle)
        }
    }

    override suspend fun write(path: String, data: ByteArray) {
        val handle = open(path, SftpOpenFlag.WRITE, SftpOpenFlag.CREATE, SftpOpenFlag.TRUNCATE)
            ?: throw SshConnectException(
                SshConnectException.Kind.Session,
                "the server refused to create $path",
            )
        try {
            when (val result = sftp.write(handle, 0, data)) {
                is SftpResult.Success -> Unit
                is SftpResult.ServerError -> throw result.toConnectException()
                is SftpResult.ProtocolError -> throw SshConnectException(
                    SshConnectException.Kind.Connect, result.message,
                )
                is SftpResult.IoError -> throw SshConnectException(
                    SshConnectException.Kind.Connect,
                    result.cause.message ?: "the SFTP connection failed",
                    result.cause,
                )
            }
        } finally {
            sftp.close(handle)
        }
    }

    override suspend fun makeDirectories(path: String) {
        // Walk the path segment by segment; SFTP has no mkdir -p, and a segment that already
        // exists as anything but a directory fails the stat check below.
        var current = if (path.startsWith('/')) "/" else ""
        for (segment in path.split('/').filter { it.isNotEmpty() }) {
            current = if (current == "/") "/$segment" else "$current/$segment"
            when (val result = sftp.stat(current)) {
                is SftpResult.Success -> Unit
                is SftpResult.ServerError -> {
                    if (result.statusCode != SftpStatusCode.NO_SUCH_FILE) throw result.toConnectException()
                    when (val made = sftp.mkdir(current)) {
                        is SftpResult.Success -> Unit
                        is SftpResult.ServerError -> {
                            // Another writer may have created it between the stat and the mkdir.
                            when (val again = sftp.stat(current)) {
                                is SftpResult.Success -> Unit
                                else -> throw made.toConnectException()
                            }
                        }
                        is SftpResult.ProtocolError -> throw SshConnectException(
                            SshConnectException.Kind.Connect, made.message,
                        )
                        is SftpResult.IoError -> throw SshConnectException(
                            SshConnectException.Kind.Connect,
                            made.cause.message ?: "the SFTP connection failed",
                            made.cause,
                        )
                    }
                }
                is SftpResult.ProtocolError -> throw SshConnectException(
                    SshConnectException.Kind.Connect, result.message,
                )
                is SftpResult.IoError -> throw SshConnectException(
                    SshConnectException.Kind.Connect,
                    result.cause.message ?: "the SFTP connection failed",
                    result.cause,
                )
            }
        }
    }

    override suspend fun rename(path: String, target: String) {
        when (val result = sftp.rename(path, target)) {
            is SftpResult.Success -> Unit
            is SftpResult.ServerError -> throw result.toConnectException()
            is SftpResult.ProtocolError -> throw SshConnectException(
                SshConnectException.Kind.Connect, result.message,
            )
            is SftpResult.IoError -> throw SshConnectException(
                SshConnectException.Kind.Connect,
                result.cause.message ?: "the SFTP connection failed",
                result.cause,
            )
        }
    }

    override suspend fun remove(path: String) {
        when (val result = sftp.remove(path)) {
            is SftpResult.Success -> Unit
            is SftpResult.ServerError -> {
                if (result.statusCode != SftpStatusCode.NO_SUCH_FILE) throw result.toConnectException()
            }
            is SftpResult.ProtocolError -> throw SshConnectException(
                SshConnectException.Kind.Connect, result.message,
            )
            is SftpResult.IoError -> throw SshConnectException(
                SshConnectException.Kind.Connect,
                result.cause.message ?: "the SFTP connection failed",
                result.cause,
            )
        }
    }

    override suspend fun realpath(path: String): String = when (val result = sftp.realpath(path)) {
        is SftpResult.Success -> result.value
        is SftpResult.ServerError -> throw result.toConnectException()
        is SftpResult.ProtocolError -> throw SshConnectException(
            SshConnectException.Kind.Connect, result.message,
        )
        is SftpResult.IoError -> throw SshConnectException(
            SshConnectException.Kind.Connect,
            result.cause.message ?: "the SFTP connection failed",
            result.cause,
        )
    }

    private suspend fun open(path: String, vararg flags: SftpOpenFlag): SftpFileHandle? =
        when (val result = sftp.open(path, flags.toSet(), SftpAttributes.EMPTY)) {
            is SftpResult.Success -> result.value
            is SftpResult.ServerError -> {
                if (result.statusCode == SftpStatusCode.NO_SUCH_FILE) null else throw result.toConnectException()
            }
            is SftpResult.ProtocolError -> throw SshConnectException(
                SshConnectException.Kind.Connect, result.message,
            )
            is SftpResult.IoError -> throw SshConnectException(
                SshConnectException.Kind.Connect,
                result.cause.message ?: "the SFTP connection failed",
                result.cause,
            )
        }

    private fun SftpResult.ServerError.toConnectException(): SshConnectException = SshConnectException(
        if (statusCode == SftpStatusCode.PERMISSION_DENIED) {
            SshConnectException.Kind.AuthFailed
        } else {
            SshConnectException.Kind.Connect
        },
        message,
    )

    private companion object {
        const val READ_CHUNK = 256 * 1024
    }
}
