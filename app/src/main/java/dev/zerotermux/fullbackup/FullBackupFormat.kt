package dev.zerotermux.fullbackup

import java.io.InputStream
import java.util.Base64
import org.json.JSONException
import org.json.JSONObject

/**
 * The on-disk format of a full data package. Changing any constant here changes the format and
 * needs a new [SCHEMA]; a reader refuses schemas it does not know instead of guessing.
 */
internal object FullBackupFormat {
    const val HEADER_FORMAT = "zerotermux-full-backup"
    const val TRAILER_FORMAT = "zerotermux-full-backup-trailer"
    const val SCHEMA = 1
    const val KDF = "PBKDF2-HMAC-SHA256"

    /** Matches the sync envelope's KDF cost; the JDK provides it, so no new dependency. */
    const val DEFAULT_ITERATIONS = 210_000
    const val MAX_ITERATIONS = 10_000_000
    const val SALT_BYTES = 16
    const val NONCE_PREFIX_BYTES = 8
    const val KEY_BITS = 256

    /** Plaintext bytes per encrypted chunk. Small enough to stream, large enough to be cheap. */
    const val CHUNK_BYTES = 1 shl 20
    const val TAG_BYTES = 16
    const val TAG_BITS = TAG_BYTES * 8
    const val MAX_JSON_BYTES = 64 * 1024

    /** Marks the last chunk; without it the stream was cut short. */
    const val FLAG_MORE: Byte = 0
    const val FLAG_FINAL: Byte = 1

    val MAGIC: ByteArray = "ZTFULL01".toByteArray(Charsets.US_ASCII)

    /**
     * Compares dotted version numbers numerically ("1.10.0" > "1.9.0"). A suffix from the first
     * hyphen on, such as "-ep.1", is a release label and is ignored.
     */
    fun compareVersions(a: String, b: String): Int {
        val pa = a.substringBefore('-').split('.')
        val pb = b.substringBefore('-').split('.')
        for (i in 0 until maxOf(pa.size, pb.size)) {
            val x = pa.getOrNull(i)?.takeWhile(Char::isDigit)?.toIntOrNull() ?: 0
            val y = pb.getOrNull(i)?.takeWhile(Char::isDigit)?.toIntOrNull() ?: 0
            if (x != y) return x.compareTo(y)
        }
        return 0
    }
}

/** Why a full package was refused or failed to restore. Each kind has its own message in the UI. */
internal enum class FullBackupFailure {
    /** Not a full package: wrong magic, or a Termux or original ZeroTermux backup. */
    NotFullPackage,

    /** Written by a newer app. [FullBackupException.requiredAppVersion] names the version needed. */
    NewerPackage,

    /**
     * The first chunk does not open. A wrong passphrase and a damaged first chunk look the same
     * to AES-GCM, so both are reported as this kind.
     */
    WrongPassphrase,

    /** The stream ends inside a chunk, or before the final chunk. */
    Truncated,

    /** Structure, authentication tags, or the trailer are malformed. */
    Damaged,

    /** The restored bytes do not match the recorded SHA-256 or counts. */
    ChecksumMismatch,

    /** An entry would be written outside the restore directory, or through a symbolic link. */
    UnsafeEntry,
}

internal class FullBackupException(
    val failure: FullBackupFailure,
    message: String,
    /** Set for [FullBackupFailure.NewerPackage]: the app version the package needs. */
    val requiredAppVersion: String? = null,
    cause: Throwable? = null,
) : Exception(message, cause)

/**
 * The plaintext header that precedes the encrypted chunks. It is authenticated: the raw header
 * bytes are the AAD of every chunk, so editing it fails the chunks rather than being trusted.
 */
internal class FullBackupHeader(
    /** Version of the app that wrote the package. */
    val appVersion: String,
    /** Oldest app version that can read the package. Written from the app version today. */
    val requiredAppVersion: String,
    /** ISO-8601 UTC creation time. */
    val createdAt: String,
    val iterations: Int,
    val salt: ByteArray,
    val noncePrefix: ByteArray,
) {
    fun toJson(): ByteArray =
        JSONObject()
            .put("format", FullBackupFormat.HEADER_FORMAT)
            .put("schema", FullBackupFormat.SCHEMA)
            .put("appVersion", appVersion)
            .put("requiredAppVersion", requiredAppVersion)
            .put("createdAt", createdAt)
            .put("kdf", FullBackupFormat.KDF)
            .put("iterations", iterations)
            .put("salt", encode(salt))
            .put("noncePrefix", encode(noncePrefix))
            .put("chunkBytes", FullBackupFormat.CHUNK_BYTES)
            .toString()
            .toByteArray(Charsets.UTF_8)

    companion object {
        /**
         * Parses and checks the header JSON. Refuses a higher schema or a package that needs a
         * newer app before any passphrase is asked for.
         */
        fun parse(json: ByteArray, currentAppVersion: String): FullBackupHeader {
            val obj = try {
                JSONObject(String(json, Charsets.UTF_8))
            } catch (e: JSONException) {
                throw FullBackupException(FullBackupFailure.Damaged, "the package header is not readable", cause = e)
            }
            if (obj.optString("format") != FullBackupFormat.HEADER_FORMAT) {
                throw FullBackupException(FullBackupFailure.NotFullPackage, "not a full data package")
            }
            val schema = obj.optInt("schema", -1)
            val required = obj.optString("requiredAppVersion")
            if (schema > FullBackupFormat.SCHEMA) {
                throw FullBackupException(
                    FullBackupFailure.NewerPackage,
                    "the package schema $schema is newer than this app reads",
                    requiredAppVersion = required.ifEmpty { null },
                )
            }
            if (schema != FullBackupFormat.SCHEMA) {
                throw FullBackupException(FullBackupFailure.Damaged, "unsupported package schema $schema")
            }
            if (required.isEmpty()) {
                throw FullBackupException(FullBackupFailure.Damaged, "the package names no required app version")
            }
            if (FullBackupFormat.compareVersions(required, currentAppVersion) > 0) {
                throw FullBackupException(
                    FullBackupFailure.NewerPackage,
                    "the package needs app version $required",
                    requiredAppVersion = required,
                )
            }
            if (obj.optString("kdf") != FullBackupFormat.KDF) {
                throw FullBackupException(FullBackupFailure.Damaged, "unsupported key derivation")
            }
            val iterations = obj.optInt("iterations", 0)
            if (iterations !in 1..FullBackupFormat.MAX_ITERATIONS) {
                throw FullBackupException(FullBackupFailure.Damaged, "unsupported key derivation cost")
            }
            if (obj.optInt("chunkBytes", -1) != FullBackupFormat.CHUNK_BYTES) {
                throw FullBackupException(FullBackupFailure.Damaged, "unsupported chunk size")
            }
            val salt = decodeField(obj, "salt", FullBackupFormat.SALT_BYTES)
            val noncePrefix = decodeField(obj, "noncePrefix", FullBackupFormat.NONCE_PREFIX_BYTES)
            return FullBackupHeader(
                appVersion = obj.optString("appVersion"),
                requiredAppVersion = required,
                createdAt = obj.optString("createdAt"),
                iterations = iterations,
                salt = salt,
                noncePrefix = noncePrefix,
            )
        }

        private fun decodeField(obj: JSONObject, name: String, size: Int): ByteArray {
            val bytes = try {
                Base64.getDecoder().decode(obj.optString(name))
            } catch (e: IllegalArgumentException) {
                throw FullBackupException(FullBackupFailure.Damaged, "the package header holds an unreadable $name", cause = e)
            }
            if (bytes.size != size) {
                throw FullBackupException(FullBackupFailure.Damaged, "the package header has a bad $name length")
            }
            return bytes
        }

        internal fun encode(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)
    }
}

/** The checks the trailer's JSON must pass against what was actually read. */
internal object FullBackupTrailer {
    fun encode(sha256: String, entries: Int, bytes: Long): ByteArray =
        JSONObject()
            .put("format", FullBackupFormat.TRAILER_FORMAT)
            .put("sha256", sha256)
            .put("entries", entries)
            .put("bytes", bytes)
            .toString()
            .toByteArray(Charsets.UTF_8)

    /** Throws [FullBackupFailure.ChecksumMismatch] when the archive is not what the writer wrote. */
    fun verify(json: ByteArray, actualSha256: String, actualEntries: Int, actualBytes: Long) {
        val obj = try {
            JSONObject(String(json, Charsets.UTF_8))
        } catch (e: JSONException) {
            throw FullBackupException(FullBackupFailure.Damaged, "the package trailer is not readable", cause = e)
        }
        if (obj.optString("format") != FullBackupFormat.TRAILER_FORMAT) {
            throw FullBackupException(FullBackupFailure.Damaged, "the package trailer has an unknown format")
        }
        val expectedEntries = obj.optInt("entries", -1)
        val expectedBytes = obj.optLong("bytes", -1L)
        val expectedSha = obj.optString("sha256")
        if (expectedSha != actualSha256 || expectedEntries != actualEntries || expectedBytes != actualBytes) {
            throw FullBackupException(
                FullBackupFailure.ChecksumMismatch,
                "the package contents do not match its recorded checksum",
            )
        }
    }
}

/** Reads the magic and header from the start of a package; used by inspection and by restore. */
internal class FullBackupPrefix(
    val header: FullBackupHeader,
    /** The exact bytes read (magic, length, JSON); the chunks authenticate them as AAD. */
    val raw: ByteArray,
)

internal fun readFullBackupPrefix(input: InputStream, currentAppVersion: String): FullBackupPrefix {
    // A file that is empty or does not begin with the magic is some other file. A file that begins
    // with a prefix of the magic and stops early was cut short, which is a different report.
    val magic = ByteArray(FullBackupFormat.MAGIC.size)
    var got = 0
    while (got < magic.size) {
        val n = input.read(magic, got, magic.size - got)
        if (n < 0) break
        got += n
    }
    if (got == 0 || !magic.copyOf(got).contentEquals(FullBackupFormat.MAGIC.copyOf(got))) {
        throw FullBackupException(FullBackupFailure.NotFullPackage, "not a full data package")
    }
    if (got < magic.size) throw truncated("the package is cut short")
    val lengthBytes = readExactOrNull(input, 4) ?: throw truncated("the package header is cut short")
    val length = java.nio.ByteBuffer.wrap(lengthBytes).int
    if (length <= 0 || length > FullBackupFormat.MAX_JSON_BYTES) {
        throw FullBackupException(FullBackupFailure.Damaged, "the package header length is out of range")
    }
    val json = readExactOrNull(input, length) ?: throw truncated("the package header is cut short")
    val header = FullBackupHeader.parse(json, currentAppVersion)
    return FullBackupPrefix(header, magic + lengthBytes + json)
}

internal fun truncated(message: String) = FullBackupException(FullBackupFailure.Truncated, message)

/** Reads exactly [count] bytes, or returns null if the stream ends first. */
internal fun readExactOrNull(input: InputStream, count: Int): ByteArray? {
    val buffer = ByteArray(count)
    var filled = 0
    while (filled < count) {
        val n = input.read(buffer, filled, count - filled)
        if (n < 0) return null
        filled += n
    }
    return buffer
}

/** One thing to put in a package. Files are opened lazily so the writer holds one at a time. */
internal class FullBackupEntry(
    /** Relative, `/`-separated, never absolute and never containing `.` or `..` segments. */
    val path: String,
    val type: FullBackupEntryType,
    /** Permission bits only (0..07777). Owner and group are recorded but do not decide restore. */
    val mode: Int,
    val uid: Int,
    val gid: Int,
    val modifiedSeconds: Long,
    /** Byte length of a regular file; 0 for the other types. */
    val size: Long = 0,
    /**
     * Target of a symbolic link, or the archive path of the first name of a hard link; null for
     * the other types.
     */
    val linkTarget: String? = null,
    /** Device numbers of a character or block device; 0 for the other types. */
    val deviceMajor: Int = 0,
    val deviceMinor: Int = 0,
    /** Opens a regular file's content. Must yield exactly [size] bytes. */
    val open: () -> InputStream = { error("only regular files have content") },
) {
    init {
        require(mode in 0..0x0FFF) { "mode $mode is not permission bits" }
        require(modifiedSeconds >= 0) { "modification times before 1970 are not archived" }
        when (type) {
            FullBackupEntryType.File -> require(size >= 0 && linkTarget == null)
            FullBackupEntryType.Directory, FullBackupEntryType.Fifo ->
                require(size == 0L && linkTarget == null)
            FullBackupEntryType.CharDevice, FullBackupEntryType.BlockDevice ->
                require(size == 0L && linkTarget == null && deviceMajor >= 0 && deviceMinor >= 0)
            FullBackupEntryType.Symlink -> require(size == 0L && !linkTarget.isNullOrEmpty())
            FullBackupEntryType.Hardlink -> {
                require(size == 0L && !linkTarget.isNullOrEmpty())
                FullBackupPaths.requireSafe(linkTarget!!)
            }
        }
    }
}

/**
 * Sockets are not an entry type: they are runtime objects the program re-creates, the same as
 * tar leaves them out. Hard links, devices and named pipes only occur in trees read through su.
 */
internal enum class FullBackupEntryType { File, Directory, Symlink, Hardlink, CharDevice, BlockDevice, Fifo }

internal data class FullBackupSummary(val entries: Int, val plainBytes: Long, val sha256: String)

internal data class FullBackupRestoreSummary(val header: FullBackupHeader, val entries: Int, val plainBytes: Long)
