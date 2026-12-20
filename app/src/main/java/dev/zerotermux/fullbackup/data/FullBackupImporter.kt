package dev.zerotermux.fullbackup.data

import dev.zerotermux.fullbackup.FullBackupException
import dev.zerotermux.fullbackup.FullBackupFailure
import dev.zerotermux.fullbackup.FullBackupHeader
import dev.zerotermux.fullbackup.FullBackupLayout
import dev.zerotermux.fullbackup.FullBackupManifest
import dev.zerotermux.fullbackup.FullBackupPaths
import dev.zerotermux.fullbackup.FullBackupRestoreSummary
import dev.zerotermux.fullbackup.readFullBackupPrefix
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Path
import java.util.concurrent.CancellationException

/** The package needs [needed] bytes of free space and [available] are free; raised before anything is written. */
internal class FullBackupSpaceException(val needed: Long, val available: Long) :
    IOException("the data needs $needed bytes and $available are free")

/** The package holds root-owned data and su is not available to write it back. */
internal class FullBackupRestoreNeedsRoot : IOException("some data can only be restored with root")

/** The checks the import runs before it writes, answered by the app layer. */
internal fun interface RestoreChecks {
    /** Throws [FullBackupSpaceException] or [FullBackupRestoreNeedsRoot] when the package cannot be restored here. */
    fun check(manifest: FullBackupManifest)
}

/** What a restore into staging produced. */
internal class RestoredPackage(
    val summary: FullBackupRestoreSummary,
    val manifest: FullBackupManifest,
    /** The Keystore-sealed secrets in the clear; null when the package carries none. Wipe after use. */
    val secretsJson: ByteArray?,
)

/** What opening a package read: the header and the manifest, with the passphrase proven right. */
internal class PackageInspection(val header: FullBackupHeader, val manifest: FullBackupManifest)

/**
 * Reads a full package. [inspect] opens the first entry only, so the confirmation dialog can show
 * what the package holds before anything is written. [restore] writes the package into staging
 * directories and leaves the live data alone; [DataSwap] switches them in afterwards.
 */
internal class FullBackupImporter(private val currentAppVersion: String) {
    private val reader = FullBackupReader(currentAppVersion)

    fun inspect(input: InputStream, passphrase: String): PackageInspection {
        val probe = readFullBackupPrefix(input, currentAppVersion)
        val header = probe.header
        val key = FullBackupCipher.deriveKey(passphrase, header.salt, header.iterations)
        val plain = ChunkDecryptor(input, key, header.noncePrefix, probe.raw)
        val tar = TarReader(plain)
        val first = tar.next() ?: throw FullBackupException(FullBackupFailure.Damaged, "the package is empty")
        return PackageInspection(header, readManifest(first, tar))
    }

    fun restore(
        input: InputStream,
        passphrase: String,
        dataStaging: Path,
        externalStaging: Path?,
        su: SuArchiveSinkFactory?,
        attributes: TreeAttributes,
        checks: RestoreChecks,
        /** Top-level names no package may write (the platform's `lib`, this feature's own directory). */
        dataReserved: Set<String>,
        externalReserved: Set<String>,
        onProgress: (done: Long) -> Unit,
        isCancelled: () -> Boolean,
        onVerifying: () -> Unit = {},
    ): RestoredPackage {
        val router = RouterSink(dataStaging, externalStaging, su, attributes, checks, dataReserved, externalReserved, isCancelled)
        try {
            val summary = reader.restore(input, passphrase, router, onProgress, onVerifying)
            return RestoredPackage(summary, router.requireManifest(), router.secrets)
        } catch (e: Throwable) {
            router.abort()
            throw e
        }
    }

    private fun readManifest(header: TarHeader, tar: TarReader): FullBackupManifest {
        if (header.path != FullBackupLayout.MANIFEST || header.type != TarFormat.TYPE_FILE) {
            throw FullBackupException(FullBackupFailure.Damaged, "the package has no manifest")
        }
        return FullBackupManifest.parse(readSmall(header, tar))
    }

    /** Sends each entry where it belongs: the manifest and secrets to memory, the rest to a tree or to su. */
    private inner class RouterSink(
        dataStaging: Path,
        externalStaging: Path?,
        private val suFactory: SuArchiveSinkFactory?,
        attributes: TreeAttributes,
        private val checks: RestoreChecks,
        private val dataReserved: Set<String>,
        private val externalReserved: Set<String>,
        private val isCancelled: () -> Boolean,
    ) : EntrySink {
        private val dataTree = TreeRestorer(dataStaging, attributes)
        private val externalTree = externalStaging?.let { TreeRestorer(it, attributes) }
        private val dataBase = dataStaging
        private var manifest: FullBackupManifest? = null
        private var suSink: SuArchiveSink? = null
        var secrets: ByteArray? = null
            private set

        fun requireManifest(): FullBackupManifest =
            manifest ?: throw FullBackupException(FullBackupFailure.Damaged, "the package has no manifest")

        override fun accept(header: TarHeader, tar: TarReader) {
            if (isCancelled()) throw CancellationException("the import was cancelled")
            val known = manifest
            if (known == null) {
                val parsed = readManifest(header, tar)
                checks.check(parsed)
                manifest = parsed
                return
            }
            when {
                header.path == FullBackupLayout.SECRETS -> {
                    if (!known.hasSecrets || secrets != null) {
                        throw FullBackupException(FullBackupFailure.Damaged, "the package lists its secrets unexpectedly")
                    }
                    secrets = readSmall(header, tar)
                }
                header.path.startsWith(FullBackupLayout.DATA) -> acceptData(known, header, tar)
                header.path.startsWith(FullBackupLayout.EXTERNAL) -> {
                    requireUnreserved(header.path.removePrefix(FullBackupLayout.EXTERNAL), externalReserved)
                    val tree = externalTree ?: throw IOException("shared storage is not available")
                    tree.restore(header.stripped(FullBackupLayout.EXTERNAL), tar)
                }
                else -> throw FullBackupException(FullBackupFailure.UnsafeEntry, "an entry is outside the package layout")
            }
        }

        private fun acceptData(known: FullBackupManifest, header: TarHeader, tar: TarReader) {
            FullBackupPaths.requireSafe(header.path.removeSuffix("/"))
            requireUnreserved(header.path.removePrefix(FullBackupLayout.DATA), dataReserved)
            val underRoot = known.suRoots.any { header.path == it || header.path.startsWith("$it/") }
            if (!underRoot) {
                dataTree.restore(header.stripped(FullBackupLayout.DATA), tar)
                return
            }
            val sink = suSink ?: suFactory?.openSink(dataBase, manifestRoots(known))?.also { suSink = it } ?: throw FullBackupRestoreNeedsRoot()
            sinkWriter(sink).put(header.stripped(FullBackupLayout.DATA), tar)
        }

        private fun manifestRoots(known: FullBackupManifest) = known.suRoots.map { it.removePrefix(FullBackupLayout.DATA) }

        private fun requireUnreserved(relative: String, reserved: Set<String>) {
            if (relative in reserved || relative.substringBefore('/') in reserved) {
                throw FullBackupException(FullBackupFailure.UnsafeEntry, "an entry names a directory the app keeps")
            }
        }

        private var writer: SuTarWriter? = null

        private fun sinkWriter(sink: SuArchiveSink): SuTarWriter =
            writer ?: SuTarWriter(sink.output).also { writer = it }

        override fun finish() {
            writer?.finish()
            suSink?.finish()
            suSink = null
            writer?.links?.takeIf { it.isNotEmpty() }?.let { suFactory?.setLinkTimes(dataBase, it) }
            dataTree.finish()
            externalTree?.finish()
        }

        fun abort() {
            suSink?.abort()
            suSink = null
        }
    }
}

/** Reads an entry of at most a few MiB into memory; the manifest and the secrets are the only ones. */
private fun readSmall(header: TarHeader, tar: TarReader): ByteArray {
    if (header.type != TarFormat.TYPE_FILE || header.size > MAX_SMALL_ENTRY) {
        throw FullBackupException(FullBackupFailure.Damaged, "a package entry is not a small file")
    }
    val out = ByteArrayOutputStream(header.size.toInt())
    tar.copyContent(header.size, out)
    return out.toByteArray()
}

private const val MAX_SMALL_ENTRY = 8L * 1024 * 1024

/** The header with the layout prefix cut from its path and, for a hard link, from its target. */
internal fun TarHeader.stripped(prefix: String): TarHeader = TarHeader(
    path = path.removePrefix(prefix),
    type = type,
    mode = mode,
    uid = uid,
    gid = gid,
    size = size,
    modifiedSeconds = modifiedSeconds,
    linkTarget = if (type == TarFormat.TYPE_HARDLINK) linkTarget?.removePrefix(prefix) else linkTarget,
    deviceMajor = deviceMajor,
    deviceMinor = deviceMinor,
)
