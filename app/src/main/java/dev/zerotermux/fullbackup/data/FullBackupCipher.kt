package dev.zerotermux.fullbackup.data

import dev.zerotermux.fullbackup.FullBackupFailure
import dev.zerotermux.fullbackup.FullBackupException
import dev.zerotermux.fullbackup.FullBackupFormat
import dev.zerotermux.fullbackup.readExactOrNull
import dev.zerotermux.fullbackup.truncated
import java.io.InputStream
import java.io.OutputStream
import java.security.SecureRandom
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * Chunked AES-GCM for full packages. The payload is cut into fixed chunks so a multi-gigabyte
 * package streams through a 1 MiB buffer; GCM alone would hold a whole stream until its tag
 * verifies. Each chunk has a unique nonce (random prefix plus counter), and its AAD binds the
 * header and a final-chunk flag, so reordering, dropping the tail, and editing the header all fail.
 */
internal object FullBackupCipher {
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private val random = SecureRandom()

    fun randomBytes(count: Int): ByteArray = ByteArray(count).also(random::nextBytes)

    fun deriveKey(passphrase: String, salt: ByteArray, iterations: Int): SecretKey {
        val spec = PBEKeySpec(passphrase.toCharArray(), salt, iterations, FullBackupFormat.KEY_BITS)
        try {
            val derived = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
            return SecretKeySpec(derived, "AES")
        } finally {
            spec.clearPassword()
        }
    }

    fun nonce(prefix: ByteArray, counter: Int): ByteArray {
        val nonce = ByteArray(prefix.size + 4)
        prefix.copyInto(nonce)
        for (i in 0 until 4) {
            nonce[prefix.size + i] = (counter ushr (24 - 8 * i)).toByte()
        }
        return nonce
    }

    fun cipher(mode: Int, key: SecretKey, nonce: ByteArray, aad: ByteArray, flag: Byte): Cipher =
        Cipher.getInstance(TRANSFORMATION).apply {
            init(mode, key, GCMParameterSpec(FullBackupFormat.TAG_BITS, nonce))
            updateAAD(aad)
            updateAAD(byteArrayOf(flag))
        }
}

/**
 * Writes plaintext as chunks. [finish] must be called once; it emits the final chunk, which
 * carries [FullBackupFormat.FLAG_FINAL] so a reader can tell a complete stream from a cut one.
 */
internal class ChunkEncryptor(
    private val out: OutputStream,
    private val key: SecretKey,
    private val noncePrefix: ByteArray,
    private val aad: ByteArray,
) : OutputStream() {
    private val buffer = ByteArray(FullBackupFormat.CHUNK_BYTES)
    private var fill = 0
    private var counter = 0
    private var finished = false

    override fun write(b: Int) {
        check(!finished) { "the stream is already finished" }
        buffer[fill++] = b.toByte()
        if (fill == FullBackupFormat.CHUNK_BYTES) emit(FullBackupFormat.FLAG_MORE)
    }

    override fun write(src: ByteArray, offset: Int, length: Int) {
        check(!finished) { "the stream is already finished" }
        var position = offset
        var remaining = length
        while (remaining > 0) {
            val n = minOf(FullBackupFormat.CHUNK_BYTES - fill, remaining)
            src.copyInto(buffer, fill, position, position + n)
            fill += n
            position += n
            remaining -= n
            if (fill == FullBackupFormat.CHUNK_BYTES) emit(FullBackupFormat.FLAG_MORE)
        }
    }

    fun finish() {
        check(!finished) { "the stream is already finished" }
        emit(FullBackupFormat.FLAG_FINAL)
        out.flush()
        finished = true
    }

    private fun emit(flag: Byte) {
        check(counter < Int.MAX_VALUE) { "the package has too many chunks" }
        val cipher = FullBackupCipher.cipher(
            Cipher.ENCRYPT_MODE,
            key,
            FullBackupCipher.nonce(noncePrefix, counter),
            aad,
            flag,
        )
        val sealed = cipher.doFinal(buffer, 0, fill)
        out.write(
            byteArrayOf(
                (sealed.size ushr 24).toByte(),
                (sealed.size ushr 16).toByte(),
                (sealed.size ushr 8).toByte(),
                sealed.size.toByte(),
                flag,
            ),
        )
        out.write(sealed)
        fill = 0
        counter++
    }
}

/**
 * Reads chunks back. A stream that ends before the final chunk is [FullBackupFailure.Truncated];
 * bytes after the final chunk are [FullBackupFailure.Damaged]; a failed tag on the first chunk
 * is [FullBackupFailure.WrongPassphrase] and a failed tag later on is [FullBackupFailure.Damaged].
 */
internal class ChunkDecryptor(
    private val input: InputStream,
    private val key: SecretKey,
    private val noncePrefix: ByteArray,
    private val aad: ByteArray,
) : InputStream() {
    private var chunk = ByteArray(0)
    private var position = 0
    private var counter = 0
    private var sawFinal = false

    override fun read(): Int {
        val one = ByteArray(1)
        return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xFF
    }

    override fun read(target: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        while (position >= chunk.size) {
            if (!nextChunk()) return -1
        }
        val n = minOf(length, chunk.size - position)
        chunk.copyInto(target, offset, position, position + n)
        position += n
        return n
    }

    /** Returns false at the end of a complete stream, and throws when the stream is not complete. */
    private fun nextChunk(): Boolean {
        if (sawFinal) {
            if (input.read() >= 0) {
                throw FullBackupException(FullBackupFailure.Damaged, "the package has data after its end")
            }
            return false
        }
        val lengthBytes = readExactOrNull(input, 4) ?: throw truncated("the package ends inside a chunk")
        val length = java.nio.ByteBuffer.wrap(lengthBytes).int
        val flagValue = input.read()
        if (flagValue < 0) throw truncated("the package ends inside a chunk")
        val flag = flagValue.toByte()
        if (flag != FullBackupFormat.FLAG_MORE && flag != FullBackupFormat.FLAG_FINAL) {
            throw FullBackupException(FullBackupFailure.Damaged, "a chunk has an unknown flag")
        }
        if (length < FullBackupFormat.TAG_BYTES || length > FullBackupFormat.CHUNK_BYTES + FullBackupFormat.TAG_BYTES) {
            throw FullBackupException(FullBackupFailure.Damaged, "a chunk has a bad length")
        }
        val sealed = readExactOrNull(input, length) ?: throw truncated("the package ends inside a chunk")
        chunk = try {
            FullBackupCipher.cipher(
                Cipher.DECRYPT_MODE,
                key,
                FullBackupCipher.nonce(noncePrefix, counter),
                aad,
                flag,
            ).doFinal(sealed)
        } catch (e: AEADBadTagException) {
            val failure = if (counter == 0) FullBackupFailure.WrongPassphrase else FullBackupFailure.Damaged
            throw FullBackupException(
                failure,
                "the passphrase is wrong, or the package is damaged",
                cause = e,
            )
        }
        position = 0
        counter++
        if (flag == FullBackupFormat.FLAG_FINAL) sawFinal = true
        return true
    }
}
