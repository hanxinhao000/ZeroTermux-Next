package dev.zerotermux.sync.data

import dev.zerotermux.sync.SyncFailure

/** The two files every sync destination holds; transports map them onto their own layout. */
internal enum class SyncObject(val fileName: String) {
    Config("config.json"),
    Keys("keys.ztenc"),
}

internal data class SyncFileStat(val size: Long, val modifiedAtMs: Long?)

/**
 * What the sync engine needs from a destination: read, write and stat the two sync objects.
 * Implementations throw [SyncException] with the matching [SyncFailure] for transport problems
 * and return null from [read]/[stat] when the object does not exist yet.
 */
internal interface SyncFileStore {
    /** Attributes of [obj], or null when it does not exist. */
    suspend fun stat(obj: SyncObject): SyncFileStat?

    /** The whole content of [obj], or null when it does not exist. */
    suspend fun read(obj: SyncObject): ByteArray?

    /** Replaces [obj] with [data], creating the remote collection when needed. */
    suspend fun write(obj: SyncObject, data: ByteArray)

    /** Ensures the remote collection exists; a no-op for stores that need none. */
    suspend fun makeDirectories()

    /** Releases the store's resources; HTTP stores hold none, SFTP closes its session. */
    suspend fun close() = Unit
}

/** A sync failure already classified for the settings page; [cause] keeps the transport detail. */
internal class SyncException(
    val failure: SyncFailure,
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause)
