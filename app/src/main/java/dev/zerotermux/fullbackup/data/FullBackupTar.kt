package dev.zerotermux.fullbackup.data

import dev.zerotermux.fullbackup.FullBackupEntry
import dev.zerotermux.fullbackup.FullBackupEntryType
import dev.zerotermux.fullbackup.FullBackupFailure
import dev.zerotermux.fullbackup.FullBackupException
import dev.zerotermux.fullbackup.readExactOrNull
import dev.zerotermux.fullbackup.truncated
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/**
 * POSIX ustar with PAX extended records, written and read by hand because the JDK has no tar.
 * Only what a full package needs is supported: regular files, directories, symbolic links, hard
 * links, character and block devices and named pipes. Sockets are runtime objects and are never
 * archived.
 * Names, link targets, sizes and IDs that do not fit the ustar fields go into a PAX record, so
 * long paths and large files round-trip instead of being truncated.
 */
internal object TarFormat {
    const val BLOCK = 512
    const val NAME_BYTES = 100
    /** Largest size and ID the ustar octal fields hold; larger values go to a PAX record. */
    const val MAX_OCTAL_SIZE = 0x1FFFFFFFFL
    const val MAX_OCTAL_ID = 0x1FFFFF
    const val MAX_PAX_BYTES = 64 * 1024

    val TYPE_FILE: Byte = '0'.code.toByte()
    val TYPE_HARDLINK: Byte = '1'.code.toByte()
    val TYPE_SYMLINK: Byte = '2'.code.toByte()
    val TYPE_CHAR: Byte = '3'.code.toByte()
    val TYPE_BLOCK: Byte = '4'.code.toByte()
    val TYPE_DIRECTORY: Byte = '5'.code.toByte()
    val TYPE_FIFO: Byte = '6'.code.toByte()
    /** Largest device number the ustar octal fields hold. */
    const val MAX_DEVICE = 0x1FFFFF
    val TYPE_PAX: Byte = 'x'.code.toByte()
    val TYPE_GLOBAL_PAX: Byte = 'g'.code.toByte()

    fun padding(size: Long): Int = ((BLOCK - size % BLOCK) % BLOCK).toInt()
}

/** Writes [FullBackupEntry] values as a ustar stream. Every byte written is also passed to [out]. */
internal class TarWriter(private val out: OutputStream) {
    fun write(entry: FullBackupEntry) {
        requireUsablePath(entry.path)
        val name = if (entry.type == FullBackupEntryType.Directory) entry.path + "/" else entry.path
        val linkName = entry.linkTarget.orEmpty()
        val size = if (entry.type == FullBackupEntryType.File) entry.size else 0L
        val pax = buildList {
            if (name.toByteArray().size > TarFormat.NAME_BYTES) add("path" to name)
            if (linkName.toByteArray().size > TarFormat.NAME_BYTES) add("linkpath" to linkName)
            if (size > TarFormat.MAX_OCTAL_SIZE) add("size" to size.toString())
            if (entry.uid > TarFormat.MAX_OCTAL_ID) add("uid" to entry.uid.toString())
            if (entry.gid > TarFormat.MAX_OCTAL_ID) add("gid" to entry.gid.toString())
        }
        if (pax.isNotEmpty()) {
            val records = paxRecords(pax)
            writeHeader(
                name = "PaxHeaders/" + entry.path.substringAfterLast('/'),
                linkName = "",
                typeflag = TarFormat.TYPE_PAX,
                mode = 0x1A4,
                uid = 0,
                gid = 0,
                size = records.size.toLong(),
                mtime = entry.modifiedSeconds,
            )
            out.write(records)
            out.write(ByteArray(TarFormat.padding(records.size.toLong())))
        }
        val typeflag = when (entry.type) {
            FullBackupEntryType.File -> TarFormat.TYPE_FILE
            FullBackupEntryType.Directory -> TarFormat.TYPE_DIRECTORY
            FullBackupEntryType.Symlink -> TarFormat.TYPE_SYMLINK
            FullBackupEntryType.Hardlink -> TarFormat.TYPE_HARDLINK
            FullBackupEntryType.CharDevice -> TarFormat.TYPE_CHAR
            FullBackupEntryType.BlockDevice -> TarFormat.TYPE_BLOCK
            FullBackupEntryType.Fifo -> TarFormat.TYPE_FIFO
        }
        require(entry.deviceMajor <= TarFormat.MAX_DEVICE && entry.deviceMinor <= TarFormat.MAX_DEVICE) {
            "a device number does not fit ustar"
        }
        writeHeader(
            name = name,
            linkName = linkName,
            typeflag = typeflag,
            mode = entry.mode,
            uid = entry.uid,
            gid = entry.gid,
            size = if (size > TarFormat.MAX_OCTAL_SIZE) 0 else size,
            mtime = entry.modifiedSeconds,
            deviceMajor = entry.deviceMajor,
            deviceMinor = entry.deviceMinor,
        )
        if (entry.type == FullBackupEntryType.File) {
            copyContent(entry, size)
            out.write(ByteArray(TarFormat.padding(size)))
        }
    }

    /** Ends the archive with the two zero blocks ustar readers expect. */
    fun finish() {
        out.write(ByteArray(2 * TarFormat.BLOCK))
    }

    private fun copyContent(entry: FullBackupEntry, size: Long) {
        // An empty file needs no read, and a mode-000 placeholder cannot be opened.
        if (size == 0L) return
        entry.open().use { input ->
            val buffer = ByteArray(64 * 1024)
            var remaining = size
            while (remaining > 0) {
                val n = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                if (n < 0) {
                    throw IOException("the file changed while it was being archived: ${entry.path}")
                }
                out.write(buffer, 0, n)
                remaining -= n
            }
        }
    }

    private fun writeHeader(
        name: String,
        linkName: String,
        typeflag: Byte,
        mode: Int,
        uid: Int,
        gid: Int,
        size: Long,
        mtime: Long,
        deviceMajor: Int = 0,
        deviceMinor: Int = 0,
    ) {
        val block = ByteArray(TarFormat.BLOCK)
        putString(block, 0, 100, name)
        putOctal(block, 100, 8, mode.toLong())
        putOctal(block, 108, 8, minOf(uid, TarFormat.MAX_OCTAL_ID).toLong())
        putOctal(block, 116, 8, minOf(gid, TarFormat.MAX_OCTAL_ID).toLong())
        putOctal(block, 124, 12, size)
        putOctal(block, 136, 12, mtime)
        for (i in 148 until 156) block[i] = ' '.code.toByte()
        block[156] = typeflag
        putString(block, 157, 100, linkName)
        "ustar\u0000".toByteArray(Charsets.US_ASCII).copyInto(block, 257)
        "00".toByteArray(Charsets.US_ASCII).copyInto(block, 263)
        putOctal(block, 329, 8, deviceMajor.toLong())
        putOctal(block, 337, 8, deviceMinor.toLong())
        var sum = 0L
        for (b in block) sum += b.toInt() and 0xFF
        // Six octal digits, a NUL, then a space: the layout ustar readers expect.
        putOctal(block, 148, 7, sum)
        block[155] = ' '.code.toByte()
        out.write(block)
    }

    private fun paxRecords(pairs: List<Pair<String, String>>): ByteArray {
        val bytes = ByteArrayOutputStream()
        for ((key, value) in pairs) {
            val body = " $key=$value\n".toByteArray(Charsets.UTF_8)
            // The length counts its own digits, so iterate to the fixed point.
            var total = body.size + 1
            while (true) {
                val next = body.size + total.toString().length
                if (next == total) break
                total = next
            }
            bytes.write("$total".toByteArray(Charsets.US_ASCII) + body)
        }
        return bytes.toByteArray()
    }

    /**
     * Writes a name into a fixed field, cut to the field width. A cut name is only the ustar
     * fallback: whenever the full value does not fit, a PAX record carries it in full.
     */
    private fun putString(block: ByteArray, offset: Int, width: Int, value: String) {
        val encoded = value.toByteArray(Charsets.UTF_8)
        encoded.copyInto(block, offset, 0, minOf(width, encoded.size))
    }

    /** Writes an octal number right-justified in [width] bytes, with a trailing NUL. */
    private fun putOctal(block: ByteArray, offset: Int, width: Int, value: Long) {
        require(value >= 0) { "a ustar number is negative" }
        val digits = java.lang.Long.toOctalString(value)
        require(digits.length <= width - 1) { "a ustar number does not fit" }
        val text = digits.padStart(width - 1, '0')
        text.toByteArray(Charsets.US_ASCII).copyInto(block, offset)
        block[offset + width - 1] = 0
    }

    private fun requireUsablePath(path: String) {
        require(path.isNotEmpty() && !path.startsWith("/") && !path.endsWith("/")) { "bad archive path" }
    }
}

/** One header as read from the archive, with any PAX overrides applied. */
internal class TarHeader(
    val path: String,
    val type: Byte,
    val mode: Int,
    val uid: Int,
    val gid: Int,
    val size: Long,
    val modifiedSeconds: Long,
    val linkTarget: String?,
    val deviceMajor: Int = 0,
    val deviceMinor: Int = 0,
)

/**
 * Reads the archive one header at a time. Content is streamed by the caller through
 * [copyContent] so a large file never sits in memory. The end of archive is the first zero block
 * followed by a second; anything else in its place is damage.
 */
internal class TarReader(private val input: InputStream) {
    /** Returns the next entry header, or null at the end-of-archive marker. */
    fun next(): TarHeader? {
        var pax: Map<String, String> = emptyMap()
        while (true) {
            val block = readBlock() ?: throw truncated("the archive ends without its end marker")
            if (block.all { it == 0.toByte() }) {
                val second = readBlock() ?: throw truncated("the archive ends without its end marker")
                if (!second.all { it == 0.toByte() }) {
                    throw damaged("the archive end marker is malformed")
                }
                return null
            }
            val header = parseHeader(block)
            when (header.type) {
                TarFormat.TYPE_PAX -> {
                    if (header.size > TarFormat.MAX_PAX_BYTES) throw damaged("a PAX record is too large")
                    val body = readExactOrNull(input, header.size.toInt()) ?: throw truncated("the archive ends inside a PAX record")
                    skip(TarFormat.padding(header.size.toLong()).toLong())
                    pax = parsePax(body)
                }
                TarFormat.TYPE_GLOBAL_PAX -> {
                    skipContent(header.size)
                }
                TarFormat.TYPE_FILE, TarFormat.TYPE_DIRECTORY, TarFormat.TYPE_SYMLINK, TarFormat.TYPE_HARDLINK,
                TarFormat.TYPE_CHAR, TarFormat.TYPE_BLOCK, TarFormat.TYPE_FIFO -> {
                    val size = pax["size"]?.toLongOrNull() ?: header.size
                    val uid = pax["uid"]?.toIntOrNull() ?: header.uid
                    val gid = pax["gid"]?.toIntOrNull() ?: header.gid
                    return TarHeader(
                        path = pax["path"] ?: header.path,
                        type = header.type,
                        mode = header.mode,
                        uid = uid,
                        gid = gid,
                        size = size,
                        modifiedSeconds = header.modifiedSeconds,
                        linkTarget = pax["linkpath"] ?: header.linkTarget,
                        deviceMajor = header.deviceMajor,
                        deviceMinor = header.deviceMinor,
                    )
                }
                else -> throw damaged("an archive entry has an unsupported type")
            }
        }
    }

    /** Copies exactly [size] content bytes to [sink] and consumes the padding that follows. */
    fun copyContent(size: Long, sink: OutputStream) {
        val buffer = ByteArray(64 * 1024)
        var remaining = size
        while (remaining > 0) {
            val n = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
            if (n < 0) throw truncated("the archive ends inside a file")
            sink.write(buffer, 0, n)
            remaining -= n
        }
        skip(TarFormat.padding(size).toLong())
    }

    private fun skipContent(size: Long) {
        skip(size + TarFormat.padding(size))
    }

    private fun skip(count: Long) {
        var remaining = count
        val buffer = ByteArray(4096)
        while (remaining > 0) {
            val n = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
            if (n < 0) throw truncated("the archive ends inside an entry")
            remaining -= n
        }
    }

    private fun readBlock(): ByteArray? = readExactOrNull(input, TarFormat.BLOCK)

    private fun parseHeader(block: ByteArray): RawHeader {
        val stored = parseOctal(block, 148, 8)
        var sum = 0L
        for (i in block.indices) {
            sum += if (i in 148 until 156) ' '.code.toLong() else (block[i].toLong() and 0xFF)
        }
        if (sum != stored) throw damaged("an archive header checksum does not match")
        if (!block.copyOfRange(257, 263).contentEquals("ustar\u0000".toByteArray(Charsets.US_ASCII))) {
            throw damaged("an archive header is not ustar")
        }
        return RawHeader(
            path = readString(block, 0, 100),
            type = block[156],
            mode = parseOctal(block, 100, 8).toInt(),
            uid = parseOctal(block, 108, 8).toInt(),
            gid = parseOctal(block, 116, 8).toInt(),
            size = parseOctal(block, 124, 12),
            modifiedSeconds = parseOctal(block, 136, 12),
            linkTarget = readString(block, 157, 100),
            deviceMajor = parseOctal(block, 329, 8).toInt(),
            deviceMinor = parseOctal(block, 337, 8).toInt(),
        )
    }

    private fun parsePax(body: ByteArray): Map<String, String> {
        val records = mutableMapOf<String, String>()
        var position = 0
        while (position < body.size) {
            var space = position
            while (space < body.size && body[space] != ' '.code.toByte()) space++
            if (space >= body.size) throw damaged("a PAX record is malformed")
            val length = String(body, position, space - position, Charsets.US_ASCII).toIntOrNull()
                ?: throw damaged("a PAX record is malformed")
            if (length <= 0 || position + length > body.size || body[position + length - 1] != '\n'.code.toByte()) {
                throw damaged("a PAX record is malformed")
            }
            val text = String(body, space + 1, position + length - space - 2, Charsets.UTF_8)
            val equals = text.indexOf('=')
            if (equals < 0) throw damaged("a PAX record is malformed")
            records[text.substring(0, equals)] = text.substring(equals + 1)
            position += length
        }
        return records
    }

    private class RawHeader(
        val path: String,
        val type: Byte,
        val mode: Int,
        val uid: Int,
        val gid: Int,
        val size: Long,
        val modifiedSeconds: Long,
        val linkTarget: String,
        val deviceMajor: Int,
        val deviceMinor: Int,
    )

    private fun damaged(message: String) =
        FullBackupException(FullBackupFailure.Damaged, message)

    private fun readString(block: ByteArray, offset: Int, width: Int): String {
        var end = offset
        while (end < offset + width && block[end] != 0.toByte()) end++
        return String(block, offset, end - offset, Charsets.UTF_8)
    }

    private fun parseOctal(block: ByteArray, offset: Int, width: Int): Long {
        var text = String(block, offset, width, Charsets.US_ASCII)
        text = text.trimEnd('\u0000', ' ').trimStart(' ')
        if (text.isEmpty()) return 0
        return text.toLongOrNull(8) ?: throw damaged("an archive header has a bad number")
    }
}
