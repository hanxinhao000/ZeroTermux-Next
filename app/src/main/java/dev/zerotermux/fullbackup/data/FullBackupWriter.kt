package dev.zerotermux.fullbackup.data

import dev.zerotermux.fullbackup.FullBackupEntry
import dev.zerotermux.fullbackup.FullBackupFormat
import dev.zerotermux.fullbackup.FullBackupHeader
import dev.zerotermux.fullbackup.FullBackupPaths
import dev.zerotermux.fullbackup.FullBackupSummary
import dev.zerotermux.fullbackup.FullBackupTrailer
import java.io.OutputStream
import java.security.MessageDigest
import java.time.Instant

/**
 * Writes a full package: magic, authenticated header, then the encrypted tar stream and a trailer
 * with the SHA-256 and counts of that tar stream. The caller owns [output] and must delete the
 * partial file when this throws, because a package without its final chunk is never valid.
 */
internal class FullBackupWriter(
    private val appVersion: String,
    private val clock: () -> Instant = Instant::now,
) {
    fun write(
        entries: Sequence<FullBackupEntry>,
        output: OutputStream,
        passphrase: String,
        iterations: Int = FullBackupFormat.DEFAULT_ITERATIONS,
    ): FullBackupSummary {
        require(passphrase.isNotEmpty()) { "a full package needs a passphrase" }
        require(iterations in 1..FullBackupFormat.MAX_ITERATIONS) { "iteration count out of range" }
        val header = FullBackupHeader(
            appVersion = appVersion,
            requiredAppVersion = appVersion,
            createdAt = clock().toString(),
            iterations = iterations,
            salt = FullBackupCipher.randomBytes(FullBackupFormat.SALT_BYTES),
            noncePrefix = FullBackupCipher.randomBytes(FullBackupFormat.NONCE_PREFIX_BYTES),
        )
        val json = header.toJson()
        val prefix = FullBackupFormat.MAGIC + lengthBytes(json.size) + json
        output.write(prefix)
        output.flush()

        val key = FullBackupCipher.deriveKey(passphrase, header.salt, iterations)
        val encryptor = ChunkEncryptor(output, key, header.noncePrefix, prefix)
        val digest = MessageDigest.getInstance("SHA-256")
        var tarBytes = 0L
        // The digest covers the tar stream only; the trailer records it and is written after.
        val tar = TarWriter(object : OutputStream() {
            override fun write(b: Int) {
                encryptor.write(b)
                digest.update(b.toByte())
                tarBytes++
            }

            override fun write(src: ByteArray, offset: Int, length: Int) {
                encryptor.write(src, offset, length)
                digest.update(src, offset, length)
                tarBytes += length
            }
        })
        var count = 0
        for (entry in entries) {
            FullBackupPaths.requireSafe(entry.path)
            tar.write(entry)
            count++
        }
        tar.finish()

        val sha256 = digest.digest().toHex()
        val trailer = FullBackupTrailer.encode(sha256, count, tarBytes)
        encryptor.write(lengthBytes(trailer.size), 0, 4)
        encryptor.write(trailer, 0, trailer.size)
        encryptor.finish()
        return FullBackupSummary(entries = count, plainBytes = tarBytes, sha256 = sha256)
    }

    private fun lengthBytes(length: Int): ByteArray =
        byteArrayOf((length ushr 24).toByte(), (length ushr 16).toByte(), (length ushr 8).toByte(), length.toByte())
}

internal fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }
