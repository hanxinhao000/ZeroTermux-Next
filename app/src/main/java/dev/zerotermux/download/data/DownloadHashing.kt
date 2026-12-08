package dev.zerotermux.download.data

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.security.MessageDigest

internal fun sha256Hex(file: File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { input ->
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            digest.update(buffer, 0, read)
        }
    }
    return digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xFF) }
}

internal fun sha256Range(file: File, start: Long, length: Long): String {
    val digest = MessageDigest.getInstance("SHA-256")
    RandomAccessFile(file, "r").use { raf ->
        raf.seek(start)
        val buffer = ByteArray(minOf(HASH_IO_BUFFER_BYTES.toLong(), length).toInt())
        var remaining = length
        while (remaining > 0) {
            val read = raf.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
            if (read < 0) throw IOException("unexpected end of file")
            digest.update(buffer, 0, read)
            remaining -= read
        }
    }
    return digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xFF) }
}

private const val HASH_IO_BUFFER_BYTES = 256 * 1024
