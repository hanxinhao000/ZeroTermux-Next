package dev.zerotermux.fullbackup.data

import dev.zerotermux.fullbackup.FullBackupContents
import dev.zerotermux.fullbackup.FullBackupEntry
import dev.zerotermux.fullbackup.FullBackupEntryType
import dev.zerotermux.fullbackup.FullBackupLayout
import dev.zerotermux.fullbackup.FullBackupManifest
import dev.zerotermux.fullbackup.FullBackupSummary
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Path
import java.time.Instant
import java.util.concurrent.CancellationException

/** The root subtrees need su and none is available. */
internal class FullBackupNeedsRoot : IOException("some data can only be read with root")

/** What one export reads. */
internal class FullBackupSources(
    val packageName: String,
    val appVersion: String,
    val appUid: Int,
    val dataDir: Path,
    /** Top-level names of [dataDir] left out (rebuilt by the system, or this feature's own scratch). */
    val dataExcludes: Set<String>,
    /** `Android/data/<package>` on shared storage, or null when it cannot be read. */
    val externalDir: Path?,
    val externalExcludes: Set<String>,
    /** Counts for the confirmation dialog, taken from the live stores by the caller. */
    val contents: FullBackupContents,
    /** The Keystore-sealed secrets in the clear, or null when there are none. */
    val secretsJson: ByteArray?,
    val su: FullBackupSu?,
)

/** Root access for the subtrees a plain read cannot take; null in [FullBackupSources.su] means none. */
internal typealias FullBackupSu = SuArchiveSource

/**
 * Writes a full package: the manifest, the secrets in the clear, the app's data directory and
 * the shared-storage directory read with the app's own permissions, and last the root-owned
 * subtrees read through su. [isCancelled] is polled between entries and inside file reads, so a
 * cancel never waits for a large file.
 */
internal class FullBackupExporter(
    private val stat: StatSource,
    private val writer: FullBackupWriter,
    private val clock: () -> Instant = Instant::now,
) {
    /** Totals the scan found; the progress denominator is these plus the su estimate. */
    class Plan internal constructor(
        val manifest: FullBackupManifest,
        internal val dataRoots: List<String>,
        val totalBytes: Long,
        /** Some data needs su, so [write] needs [FullBackupSources.su]. */
        val needsRoot: Boolean,
    )

    fun plan(sources: FullBackupSources): Plan {
        val data = DataTreeWalker(stat, sources.appUid, FullBackupLayout.DATA) { it in sources.dataExcludes || topName(it) in sources.dataExcludes }
            .scan(sources.dataDir)
        val external = sources.externalDir?.let { dir ->
            DataTreeWalker(stat, null, FullBackupLayout.EXTERNAL) { it in sources.externalExcludes || topName(it) in sources.externalExcludes }.scan(dir)
        }
        val suBytes = if (data.suRoots.isEmpty()) 0L else sources.su?.estimateBytes(sources.dataDir, data.suRoots) ?: 0L
        val manifest = FullBackupManifest(
            packageName = sources.packageName,
            appUid = sources.appUid,
            appVersion = sources.appVersion,
            createdAt = clock().toString(),
            contents = sources.contents.copy(bytes = data.bytes + (external?.bytes ?: 0L) + suBytes),
            dataBytes = data.bytes + suBytes,
            externalBytes = external?.bytes ?: 0L,
            suRoots = data.suRoots.map { FullBackupLayout.DATA + it },
            hasSecrets = sources.secretsJson != null,
        )
        return Plan(manifest, data.suRoots, manifest.dataBytes + manifest.externalBytes, needsRoot = data.suRoots.isNotEmpty())
    }

    fun write(
        sources: FullBackupSources,
        plan: Plan,
        output: OutputStream,
        passphrase: String,
        onProgress: (done: Long, total: Long) -> Unit,
        isCancelled: () -> Boolean,
    ): FullBackupSummary {
        if (plan.needsRoot && sources.su == null) throw FullBackupNeedsRoot()
        var done = 0L
        fun checkpoint(added: Long) {
            if (isCancelled()) throw CancellationException("the export was cancelled")
            done += added
            onProgress(done.coerceAtMost(plan.totalBytes), plan.totalBytes)
        }

        fun counted(entries: Sequence<FullBackupEntry>): Sequence<FullBackupEntry> = entries.map { entry ->
            checkpoint(0)
            if (entry.type != FullBackupEntryType.File) entry else entry.withOpen {
                CountingInput(entry.open()) { checkpoint(it.toLong()) }
            }
        }

        val dataTree = DataTreeWalker(stat, sources.appUid, FullBackupLayout.DATA) { it in sources.dataExcludes || topName(it) in sources.dataExcludes }
        val externalTree = sources.externalDir?.let {
            DataTreeWalker(stat, null, FullBackupLayout.EXTERNAL) { it in sources.externalExcludes || topName(it) in sources.externalExcludes }
        }
        var suArchive: SuArchive? = null
        try {
            val entries = sequence {
                yield(blob(FullBackupLayout.MANIFEST, plan.manifest.toJson()))
                sources.secretsJson?.let { yield(blob(FullBackupLayout.SECRETS, it)) }
                yieldAll(counted(dataTree.entries(sources.dataDir)))
                if (externalTree != null && sources.externalDir != null) {
                    yieldAll(counted(externalTree.entries(sources.externalDir)))
                }
                if (plan.dataRoots.isNotEmpty()) {
                    val su = requireNotNull(sources.su) { "the plan needs su" }
                    val archive = su.open(sources.dataDir, plan.dataRoots)
                    suArchive = archive
                    yieldAll(counted(readSuTar(archive.input, FullBackupLayout.DATA)))
                }
            }
            val summary = writer.write(entries, output, passphrase)
            suArchive?.finish()
            return summary
        } finally {
            suArchive?.close()
        }
    }

    private fun blob(path: String, bytes: ByteArray) = FullBackupEntry(
        path = path,
        type = FullBackupEntryType.File,
        mode = 0x180,
        uid = 0,
        gid = 0,
        modifiedSeconds = clock().epochSecond,
        size = bytes.size.toLong(),
        open = { bytes.inputStream() },
    )

    private fun topName(relative: String) = relative.substringBefore('/')
}

private fun FullBackupEntry.withOpen(open: () -> InputStream) = FullBackupEntry(
    path = path,
    type = type,
    mode = mode,
    uid = uid,
    gid = gid,
    modifiedSeconds = modifiedSeconds,
    size = size,
    linkTarget = linkTarget,
    deviceMajor = deviceMajor,
    deviceMinor = deviceMinor,
    open = open,
)

/** Reports how many bytes each read returned, so progress and cancel track the data and not the entry count. */
private class CountingInput(private val source: InputStream, private val onRead: (Int) -> Unit) : InputStream() {
    override fun read(): Int {
        val b = source.read()
        if (b >= 0) onRead(1)
        return b
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        val n = source.read(b, off, len)
        if (n > 0) onRead(n)
        return n
    }

    override fun close() = source.close()
}
