package dev.zerotermux.environment.data

import com.github.luben.zstd.ZstdOutputStream
import dev.zerotermux.environment.BackupInspection
import dev.zerotermux.environment.Distribution
import dev.zerotermux.environment.RootfsSource
import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.environment.UnpackFailure
import dev.zerotermux.runtime.ElfArchitecture
import java.io.File
import java.io.FileOutputStream
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.archivers.tar.TarConstants
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.apache.commons.compress.compressors.xz.XZCompressorOutputStream
import java.util.zip.GZIPOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import dev.zerotermux.runtime.data.TermuxBootstrap

/**
 * The backup probe's contract: the three importable layouts are told apart by content, the
 * architecture check refuses foreign packages naming both sides, and broken files report
 * Unsupported instead of throwing.
 */
class BackupProbeTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private lateinit var work: File

    @Before
    fun setUp() {
        work = temporaryFolder.newFolder("work")
    }

    private class Entry(
        val name: String,
        val content: ByteArray? = null,
        val dir: Boolean = false,
    )

    private fun elf(machine: Int): ByteArray = ByteArray(20).also {
        it[0] = 0x7F.toByte(); it[1] = 'E'.code.toByte(); it[2] = 'L'.code.toByte(); it[3] = 'F'.code.toByte()
        it[4] = 2; it[5] = 1 // ELFCLASS64, little-endian
        it[18] = (machine and 0xFF).toByte(); it[19] = (machine shr 8).toByte()
    }

    private val arm64 = elf(183)
    private val x86_64 = elf(62)

    private fun tar(entries: List<Entry>, compression: String = "none"): File {
        val file = File(work, "probe-${System.nanoTime()}.tar")
        val raw = FileOutputStream(file)
        val out = when (compression) {
            "gz" -> TarArchiveOutputStream(GZIPOutputStream(raw))
            "xz" -> TarArchiveOutputStream(XZCompressorOutputStream(raw))
            "bz2" -> TarArchiveOutputStream(BZip2CompressorOutputStream(raw))
            "zst" -> TarArchiveOutputStream(ZstdOutputStream(raw))
            else -> TarArchiveOutputStream(raw)
        }
        out.use { tar ->
            entries.forEach { e ->
                val entry = if (e.dir) {
                    TarArchiveEntry(e.name, TarConstants.LF_DIR)
                } else {
                    TarArchiveEntry(e.name).apply { size = e.content!!.size.toLong() }
                }
                tar.putArchiveEntry(entry)
                e.content?.let { tar.write(it) }
                tar.closeArchiveEntry()
            }
        }
        raw.close()
        return file
    }

    /** The manifest the exporter writes, round-tripped through the probe that reads it back. */
    private fun manifestJson(format: String, runtime: RuntimeKind = RuntimeKind.PRoot) = when (format) {
        "zerotermux-rootfs" -> distroManifestJson(
            name = "TestEnv", distributionId = "alpine", release = "3.19",
            arch = "arm64", runtime = runtime,
            createdAt = 1700000000000L, appVersion = "1.0",
        ).toByteArray()
        // The manifest earlier releases wrote into a Termux export; they stay importable.
        else -> ("""{"format":"zerotermux-backup","schema":1,"name":"TestEnv",""" +
            """"createdAt":1700000000000,"runtime":"termux","appVersion":"1.0"}""").toByteArray()
    }

    private fun osRelease(id: String, version: String, pretty: String) =
        "ID=$id\nVERSION_ID=$version\nPRETTY_NAME=\"$pretty\"\n".toByteArray()

    private fun probe(file: File, deviceArch: ElfArchitecture = ElfArchitecture.Arm64) =
        BackupProbe.probe(file, BackupProbe.detectCompression(file), deviceArch)

    // ---- format detection -----------------------------------------------------

    @Test
    fun ownDistroExportIsDetectedWithManifestFields() {
        val archive = tar(
            listOf(
                Entry("zerotermux-next.json", manifestJson("zerotermux-rootfs")),
                Entry("rootfs/", dir = true),
                Entry("rootfs/etc/", dir = true),
                Entry("rootfs/etc/os-release", osRelease("alpine", "3.19.0", "Alpine Linux v3.19")),
                Entry("rootfs/bin/", dir = true),
                Entry("rootfs/bin/sh", arm64),
            ),
        )
        val result = probe(archive)
        val distro = result as BackupInspection.Distro
        assertEquals("TestEnv", distro.name)
        assertEquals("alpine", distro.distributionId)
        assertEquals("3.19", distro.release)
        assertEquals("zerotermux-rootfs", distro.format)
        assertEquals(dev.zerotermux.environment.RuntimeKind.PRoot, distro.runtime)
        assertEquals(1700000000000L, distro.createdAt)
        assertTrue(distro.installedSize > 0)
    }

    @Test
    fun ownDistroExportRecordsEveryRuntimeKind() {
        // The package records the runtime its environment ran on; the probe must hand
        // each of the three rootfs runtimes back to the review page unchanged.
        for (runtime in listOf(RuntimeKind.PRoot, RuntimeKind.ChrootNg, RuntimeKind.Chroot)) {
            val archive = tar(
                listOf(
                    Entry("zerotermux-next.json", manifestJson("zerotermux-rootfs", runtime)),
                    Entry("rootfs/", dir = true),
                    Entry("rootfs/etc/", dir = true),
                    Entry("rootfs/etc/os-release", osRelease("alpine", "3.19.0", "Alpine Linux v3.19")),
                    Entry("rootfs/bin/", dir = true),
                    Entry("rootfs/bin/sh", arm64),
                ),
            )
            val distro = probe(archive) as BackupInspection.Distro
            assertEquals("runtime $runtime", runtime, distro.runtime)
        }
    }

    @Test
    fun manifestWithoutRuntimeReadsNull() {
        // Packages written before the runtime field existed carry no "runtime" key;
        // the inspection reports null so the caller falls back to the device default.
        val legacy = ("""{"format":"zerotermux-rootfs","schema":1,"name":"OldEnv",""" +
            """"distribution":"debian","release":"12","arch":"arm64",""" +
            """"createdAt":1700000000000,"appVersion":"1.0"}""").toByteArray()
        val archive = tar(
            listOf(
                Entry("zerotermux-next.json", legacy),
                Entry("rootfs/", dir = true),
                Entry("rootfs/etc/", dir = true),
                Entry("rootfs/etc/os-release", osRelease("debian", "12", "Debian GNU/Linux 12")),
                Entry("rootfs/bin/", dir = true),
                Entry("rootfs/bin/sh", arm64),
            ),
        )
        val distro = probe(archive) as BackupInspection.Distro
        assertNull(distro.runtime)
    }

    @Test
    fun ownTermuxExportIsDetectedAsTermuxEnv() {
        val prefix = "data/data/com.termux/files"
        val archive = tar(
            listOf(
                Entry("zerotermux-next.json", manifestJson("zerotermux-backup")),
                Entry("$prefix/", dir = true),
                Entry("$prefix/usr/", dir = true),
                Entry("$prefix/usr/bin/", dir = true),
                Entry("$prefix/usr/bin/sh", arm64),
                Entry("$prefix/home/", dir = true),
                Entry("$prefix/home/.bashrc", "# hi\n".toByteArray()),
            ),
        )
        val result = probe(archive)
        assertTrue(result is BackupInspection.TermuxEnv)
        assertEquals("TestEnv", (result as BackupInspection.TermuxEnv).name)
    }

    @Test
    fun ownPreviousTermuxExportKeepsItsRecordedNameAndTime() {
        val prefix = "data/data/com.termux/files"
        val archive = tar(
            listOf(
                Entry("zerotermux-next.json", manifestJson("zerotermux-backup")),
                Entry("$prefix/usr/bin/sh", arm64),
                Entry("$prefix/home/.bashrc", "# hi\n".toByteArray()),
            ),
            "zst",
        )
        val termux = probe(archive) as BackupInspection.TermuxEnv
        assertEquals("TestEnv", termux.name)
        assertEquals(1700000000000L, termux.createdAt)
        assertEquals("data/data/com.termux/files/", termux.entryPrefix)
    }

    @Test
    fun exportOfThisAppReadsBackNamedByTheInfoFile() {
        val prefix = "data/data/com.termux/files"
        val info = """{"systemName":"My Termux","dir":"/data/data/com.termux/files","time":"2026-05-30 12:43:07"}"""
        val archive = tar(
            listOf(
                Entry("$prefix/usr/bin/sh", arm64),
                Entry("$prefix/home/.bashrc", "# hi\n".toByteArray()),
                Entry("$prefix/xinhao_system.infoJson", info.toByteArray()),
            ),
            "gz",
        )
        val termux = probe(archive) as BackupInspection.TermuxEnv
        assertEquals("My Termux", termux.name)
        assertEquals("data/data/com.termux/files/", termux.entryPrefix)
    }

    @Test
    fun officialTermuxBackupOfUsrOnlyIsTermuxEnv() {
        // termux-backup runs `tar -C <files> ./usr`: members start with "./usr", no home.
        for (compression in listOf("none", "gz", "xz", "bz2", "zst")) {
            val archive = tar(
                listOf(
                    Entry("./usr", dir = true),
                    Entry("./usr/bin", dir = true),
                    Entry("./usr/bin/sh", arm64),
                    Entry("./usr/etc/profile", "# p\n".toByteArray()),
                ),
                compression,
            )
            val termux = probe(archive) as BackupInspection.TermuxEnv
            assertNull(compression, termux.name)
            assertEquals(compression, "", termux.entryPrefix)
        }
    }

    @Test
    fun officialTermuxBackupOfForeignArchitectureIsRefused() {
        val archive = tar(listOf(Entry("./usr/bin/sh", x86_64)))
        val refused = probe(archive, ElfArchitecture.Arm64) as BackupInspection.ArchMismatch
        assertEquals(ElfArchitecture.X86_64, refused.packageArch)
    }

    @Test
    fun wholeFilesTreeTarredFromItsParentIsTermuxEnv() {
        val archive = tar(
            listOf(
                Entry("files/usr/bin/sh", arm64),
                Entry("files/home/.bashrc", "# hi\n".toByteArray()),
                Entry("files/xinhao_system.infoJson", """{"systemName":"Boxed"}""".toByteArray()),
            ),
        )
        val termux = probe(archive) as BackupInspection.TermuxEnv
        assertEquals("Boxed", termux.name)
        assertEquals("files/", termux.entryPrefix)
    }

    @Test
    fun wholeFilesTreeTarredFromInsideItIsTermuxEnv() {
        val archive = tar(
            listOf(
                Entry("./usr/bin/sh", arm64),
                Entry("./home/.bashrc", "# hi\n".toByteArray()),
                Entry("./xinhao_system.infoJson", """{"systemName":"Inside"}""".toByteArray()),
            ),
        )
        val termux = probe(archive) as BackupInspection.TermuxEnv
        assertEquals("Inside", termux.name)
        assertEquals("", termux.entryPrefix)
    }

    @Test
    fun rootfsWithItsOwnUsrIsNotMistakenForATermuxPrefix() {
        val archive = tar(
            listOf(
                Entry("etc/os-release", osRelease("alpine", "3.19", "Alpine")),
                Entry("usr/bin/env", arm64),
                Entry("bin/sh", arm64),
            ),
        )
        assertTrue(probe(archive) is BackupInspection.Distro)
    }

    @Test
    fun usrWithoutABinDirectoryIsNotATermuxPrefix() {
        val archive = tar(listOf(Entry("usr/share/doc/readme", "x".toByteArray())))
        assertEquals(BackupInspection.Unsupported, probe(archive))
    }

    @Test
    fun brokenTermuxBackupIsUnreadableNotImportable() {
        val good = tar(listOf(Entry("./usr/bin/sh", ByteArray(4096) { 1 })), "gz")
        val broken = File(work, "broken.tar.gz").apply { writeBytes(good.readBytes().copyOf(60)) }
        assertTrue(probe(broken) !is BackupInspection.TermuxEnv)
    }

    @Test
    fun originalInfoFileWithADateTimeStillNamesTheEnvironment() {
        // The current original app writes the time as "yyyy-MM-dd HH:mm:ss", not a number.
        val prefix = "data/data/com.termux/files"
        val info = """{"systemName":"Phone","dir":"$prefix","time":"2026-05-30 12:43:07"}"""
        val archive = tar(
            listOf(
                Entry("$prefix/usr/bin/sh", arm64),
                Entry("$prefix/home/.bashrc", "x".toByteArray()),
                Entry("$prefix/xinhao_system.infoJson", info.toByteArray()),
            ),
            "gz",
        )
        assertEquals("Phone", (probe(archive) as BackupInspection.TermuxEnv).name)
    }

    @Test
    fun legacyBackupWithEmbeddedDistroOffersDistroAndTermux() {
        val prefix = "data/data/com.termux/files"
        val archive = tar(
            listOf(
                Entry("$prefix/usr/", dir = true),
                Entry("$prefix/usr/bin/", dir = true),
                Entry("$prefix/usr/bin/sh", arm64),
                Entry("$prefix/home/", dir = true),
                Entry("$prefix/home/Debian/", dir = true),
                Entry("$prefix/home/Debian/etc/", dir = true),
                Entry("$prefix/home/Debian/etc/os-release", osRelease("debian", "12", "Debian GNU/Linux 12")),
                Entry("$prefix/home/Debian/bin/", dir = true),
                Entry("$prefix/home/Debian/bin/sh", arm64),
            ),
        )
        val result = probe(archive)
        val distro = result as BackupInspection.Distro
        assertEquals("zerotermux-backup", distro.format)
        assertEquals("$prefix/home/Debian", distro.entryPrefix)
        assertEquals("debian", distro.distributionId)
        assertTrue(distro.termuxOffered)
    }

    @Test
    fun legacyBackupWithoutDistroIsTermuxEnv() {
        val prefix = "data/data/com.termux/files"
        val archive = tar(
            listOf(
                Entry("$prefix/usr/", dir = true),
                Entry("$prefix/usr/bin/", dir = true),
                Entry("$prefix/usr/bin/sh", arm64),
                Entry("$prefix/home/", dir = true),
                Entry("$prefix/home/.bashrc", "# hi\n".toByteArray()),
            ),
        )
        assertTrue(probe(archive) is BackupInspection.TermuxEnv)
    }

    @Test
    fun plainRootfsTarIsDetected() {
        val archive = tar(
            listOf(
                Entry("etc/", dir = true),
                Entry("etc/os-release", osRelease("alpine", "3.19.0", "Alpine Linux v3.19")),
                Entry("bin/", dir = true),
                Entry("bin/sh", arm64),
            ),
        )
        val result = probe(archive)
        val distro = result as BackupInspection.Distro
        assertEquals("rootfs-tar", distro.format)
        assertEquals("alpine", distro.distributionId)
    }

    @Test
    fun ownRootfsExportWithoutManifestStillDetects() {
        val archive = tar(
            listOf(
                Entry("rootfs/", dir = true),
                Entry("rootfs/etc/", dir = true),
                Entry("rootfs/etc/os-release", osRelease("debian", "12", "Debian GNU/Linux 12")),
                Entry("rootfs/bin/", dir = true),
                Entry("rootfs/bin/sh", arm64),
            ),
        )
        val result = probe(archive)
        val distro = result as BackupInspection.Distro
        assertEquals("zerotermux-rootfs", distro.format)
        assertEquals("debian", distro.distributionId)
    }

    @Test
    fun osReleaseArchIsDetectedAsArch() {
        val archive = tar(
            listOf(
                Entry("etc/", dir = true),
                Entry("etc/os-release", osRelease("arch", "2026.01.0", "Arch Linux")),
                Entry("bin/", dir = true),
                Entry("bin/sh", arm64),
            ),
        )
        val distro = probe(archive) as BackupInspection.Distro
        assertEquals(Distribution.Arch, distro.distribution)
        assertEquals("arch", distro.distributionId)
    }

    // ---- architecture refusal ---------------------------------------------------

    @Test
    fun foreignArchitectureIsRefusedNamingBoth() {
        val archive = tar(
            listOf(
                Entry("etc/", dir = true),
                Entry("etc/os-release", osRelease("alpine", "3.19.0", "Alpine Linux v3.19")),
                Entry("bin/", dir = true),
                Entry("bin/sh", x86_64),
            ),
        )
        val result = probe(archive, deviceArch = ElfArchitecture.Arm64)
        val mismatch = result as BackupInspection.ArchMismatch
        assertEquals(ElfArchitecture.X86_64, mismatch.packageArch)
        assertEquals(ElfArchitecture.Arm64, mismatch.deviceArch)
    }

    @Test
    fun unknownArchitectureDoesNotRefuse() {
        val archive = tar(
            listOf(
                Entry("etc/", dir = true),
                Entry("etc/os-release", osRelease("alpine", "3.19.0", "Alpine Linux v3.19")),
                Entry("bin/", dir = true),
                Entry("bin/sh", "#!/bin/sh\nnot-an-elf".toByteArray()),
            ),
        )
        assertTrue(probe(archive) is BackupInspection.Distro)
    }

    @Test
    fun mixedArchitectureDoesNotRefuse() {
        // The sampled ELFs disagree, so no single architecture can be claimed: like an
        // unreadable ELF the package is not refused, and archive order decides nothing.
        val archive = tar(
            listOf(
                Entry("etc/", dir = true),
                Entry("etc/os-release", osRelease("alpine", "3.19.0", "Alpine Linux v3.19")),
                Entry("bin/", dir = true),
                Entry("bin/sh", x86_64),
                Entry("bin/tool", arm64),
            ),
        )
        assertTrue(probe(archive, deviceArch = ElfArchitecture.Arm64) is BackupInspection.Distro)
    }

    // ---- corrupt and unrelated files --------------------------------------------

    @Test
    fun garbageFileIsUnsupported() {
        val file = File(work, "junk.bin")
        file.writeBytes(byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8))
        assertEquals(BackupInspection.Unsupported, probe(file))
    }

    @Test
    fun unrelatedTarIsUnsupported() {
        val archive = tar(
            listOf(
                Entry("photos/", dir = true),
                Entry("photos/cat.jpg", byteArrayOf(1, 2, 3)),
                Entry("notes.txt", "hello".toByteArray()),
            ),
        )
        assertEquals(BackupInspection.Unsupported, probe(archive))
    }

    @Test
    fun archiveCutOffMidScanIsUnreadable() {
        // A compressed backup that breaks off is a damaged copy, not a different kind of file.
        val whole = tar(
            listOf(Entry("etc/", dir = true), Entry("etc/os-release", ByteArray(64 * 1024) { 'a'.code.toByte() })),
            compression = "gz",
        )
        val cut = File(work, "cut.tar.gz")
        cut.writeBytes(whole.readBytes().copyOf((whole.length() / 2).toInt()))
        assertEquals(BackupInspection.Unreadable, probe(cut))
    }

    @Test
    fun emptyFileIsUnsupported() {
        val file = File(work, "empty.tar")
        file.writeBytes(ByteArray(0))
        assertEquals(BackupInspection.Unsupported, probe(file))
    }

    @Test
    fun truncatedArchiveFailsAtUnpack() {
        // Detection is name-based and may still call this a rootfs; the unpacker is the
        // gate that refuses a tar it cannot read to the end.
        val archive = tar(
            listOf(
                Entry("etc/", dir = true),
                Entry("etc/os-release", osRelease("alpine", "3", "Alpine")),
            ),
        )
        val cut = File(work, "cut.tar")
        archive.inputStream().use { input ->
            cut.outputStream().use { out ->
                val buffer = ByteArray(512)
                var read = input.read(buffer)
                var written = 0
                // Keep only the first block: the rest of the archive is gone.
                while (read >= 0 && written < buffer.size) {
                    out.write(buffer, 0, read)
                    written += read
                    read = input.read(buffer)
                }
            }
        }
        val staging = File(work, "staging-cut")
        val source = RootfsSource(
            itemId = "t", url = "", sha256 = "", size = 0, chunkSize = null,
            chunkSha256 = emptyList(), format = "rootfs-tar", compression = "none",
            distribution = "alpine", release = "", installedSize = 0,
        )
        val result = runCatching {
            RootfsUnpack.unpack(cut, staging, staging, source)
        }.getOrNull()
        assertTrue(result !is RootfsUnpack.Result.Success)
    }

    // ---- compression detection ---------------------------------------------------

    @Test
    fun compressionIsReadFromMagicBytes() {
        assertEquals("zst", BackupProbe.detectCompression(tar(listOf(Entry("a", "x".toByteArray())), "zst")))
        assertEquals("xz", BackupProbe.detectCompression(tar(listOf(Entry("a", "x".toByteArray())), "xz")))
        assertEquals("gz", BackupProbe.detectCompression(tar(listOf(Entry("a", "x".toByteArray())), "gz")))
        assertEquals("bz2", BackupProbe.detectCompression(tar(listOf(Entry("a", "x".toByteArray())), "bz2")))
        assertEquals("none", BackupProbe.detectCompression(tar(listOf(Entry("a", "x".toByteArray())))))
    }

    @Test
    fun compressedArchivesProbeTheSame() {
        val entries = listOf(
            Entry("etc/", dir = true),
            Entry("etc/os-release", osRelease("alpine", "3.19.0", "Alpine Linux v3.19")),
            Entry("bin/", dir = true),
            Entry("bin/sh", arm64),
        )
        listOf("zst", "xz", "gz", "bz2").forEach { compression ->
            val result = probe(tar(entries, compression))
            assertTrue("$compression should detect", result is BackupInspection.Distro)
        }
    }

    // ---- unpack prefix (the B6 fix) ----------------------------------------------

    private fun unpackSource(format: String, entryPrefix: String? = null, compression: String = "none") =
        RootfsSource(
            itemId = "test", url = "backup/test.tar", sha256 = "", size = 0,
            chunkSize = null, chunkSha256 = emptyList(),
            format = format, compression = compression,
            distribution = "debian", release = "", installedSize = 0,
            entryPrefix = entryPrefix,
        )

    @Test
    fun backupUnpackWithoutInspectedPrefixIsRefused() {
        val prefix = "data/data/com.termux/files"
        val archive = tar(
            listOf(
                Entry("$prefix/home/", dir = true),
                Entry("$prefix/home/Debian/", dir = true),
                Entry("$prefix/home/Debian/etc/", dir = true),
                Entry("$prefix/home/Debian/etc/os-release", "ID=debian\n".toByteArray()),
            ),
        )
        val staging = File(work, "staging-refused")
        val result = RootfsUnpack.unpack(
            archive, staging, staging, unpackSource("zerotermux-backup"),
        )
        assertEquals(
            RootfsUnpack.Result.Failure(UnpackFailure.Unsupported),
            result,
        )
    }

    @Test
    fun backupUnpackUsesTheInspectedPrefixNotFirstHomeChild() {
        val prefix = "data/data/com.termux/files"
        // Two distro-looking children: the inspection names the second one; the unpacker
        // must honor it rather than taking whichever home/ entry came first.
        val archive = tar(
            listOf(
                Entry("$prefix/home/", dir = true),
                Entry("$prefix/home/Notes/", dir = true),
                Entry("$prefix/home/Notes/readme.txt", "notes".toByteArray()),
                Entry("$prefix/home/Debian/", dir = true),
                Entry("$prefix/home/Debian/etc/", dir = true),
                Entry("$prefix/home/Debian/etc/os-release", "ID=debian\n".toByteArray()),
            ),
        )
        val staging = File(work, "staging-prefix")
        val result = RootfsUnpack.unpack(
            archive, staging, staging,
            unpackSource("zerotermux-backup", entryPrefix = "$prefix/home/Debian"),
        )
        assertTrue(result is RootfsUnpack.Result.Success)
        assertEquals("ID=debian\n", File(staging, "etc/os-release").readText())
        assertTrue(!File(staging, "readme.txt").exists())
    }

    @Test
    fun catalogBackupResolvesItsEmbeddedPrefix() {
        val prefix = "data/data/com.termux/files"
        val archive = tar(
            listOf(
                Entry("$prefix/usr/", dir = true),
                Entry("$prefix/usr/bin/", dir = true),
                Entry("$prefix/usr/bin/sh", arm64),
                Entry("$prefix/home/", dir = true),
                Entry("$prefix/home/Debian/", dir = true),
                Entry("$prefix/home/Debian/etc/", dir = true),
                Entry("$prefix/home/Debian/etc/os-release", osRelease("debian", "12", "Debian")),
                Entry("$prefix/home/Debian/bin/", dir = true),
                Entry("$prefix/home/Debian/bin/sh", arm64),
            ),
        )
        val resolved = BackupProbe.embeddedRootfsPrefix(archive, "none")
        assertEquals("$prefix/home/Debian", resolved)
    }

    // ---- scan budgets and cancellation ------------------------------------------

    @Test
    fun tooManyEntriesFailAsUnrecognizable() {
        val archive = tar((1..8).map { Entry("f$it.txt", "x".toByteArray()) })
        val result = BackupProbe.probe(
            archive, "none", ElfArchitecture.Arm64,
            limits = BackupProbe.ProbeLimits(maxEntries = 4),
        )
        assertTrue("expected Unsupported, got $result", result is BackupInspection.Unsupported)
    }

    @Test
    fun collectedTextFloodFailsAsUnrecognizable() {
        val entries = listOf(Entry("rootfs/", dir = true)) +
            (1..6).map { Entry("rootfs/d$it/etc/os-release", osRelease("d$it", "1", "D$it")) }
        val archive = tar(entries)
        val result = BackupProbe.probe(
            archive, "none", ElfArchitecture.Arm64,
            limits = BackupProbe.ProbeLimits(maxTexts = 3),
        )
        assertTrue("expected Unsupported, got $result", result is BackupInspection.Unsupported)
    }

    @Test
    fun osReleaseFloodFailsAsUnrecognizable() {
        val entries = mutableListOf<Entry>(Entry("rootfs/", dir = true))
        entries += Entry("rootfs/etc/os-release", osRelease("alpine", "3.19.0", "Alpine Linux v3.19"))
        repeat(40) { entries += Entry("rootfs/x$it/etc/os-release", osRelease("d$it", "1", "D$it")) }
        val archive = tar(entries)
        val result = BackupProbe.probe(
            archive, "none", ElfArchitecture.Arm64,
            limits = BackupProbe.ProbeLimits(maxOsReleases = 4),
        )
        assertTrue("expected Unsupported, got $result", result is BackupInspection.Unsupported)
    }

    @Test
    fun launcherScriptFloodFailsInsteadOfDegrading() {
        // A Termux backup whose home/ carries more launcher scripts than the cap must
        // fail as unrecognizable: silently dropping the extras would still report
        // TermuxEnv while describing a tree the archive does not hold.
        val prefix = "data/data/com.termux/files"
        val entries = mutableListOf(
            Entry("$prefix/usr/", dir = true),
            Entry("$prefix/usr/bin/", dir = true),
            Entry("$prefix/usr/bin/sh", arm64),
            Entry("$prefix/home/", dir = true),
            Entry("$prefix/home/.bashrc", "#\n".toByteArray()),
        )
        repeat(70) {
            entries += Entry(
                "$prefix/home/start$it.sh",
                "#!/data/data/com.termux/files/usr/bin/sh\n".toByteArray(),
            )
        }
        val result = probe(tar(entries))
        assertTrue("expected Unsupported, got $result", result is BackupInspection.Unsupported)
    }

    @Test
    fun aCancelledProbePropagatesInsteadOfReadingAsUnsupported() {
        val archive = tar(
            listOf(Entry("a/", dir = true), Entry("b/", dir = true), Entry("c/", dir = true)),
        )
        try {
            BackupProbe.probe(archive, "none", ElfArchitecture.Arm64) {
                throw kotlinx.coroutines.CancellationException()
            }
            throw AssertionError("a cancelled probe must propagate, not read as unsupported")
        } catch (e: kotlinx.coroutines.CancellationException) {
            // expected
        }
    }

    @Test
    fun ownRootfsExportStopsReadingOnceIdentified() {
        // The manifest plus the first rootfs/ member already decide the verdict; members
        // after them cannot change it, so the scan stops decompressing the archive.
        val entries = mutableListOf(
            Entry("zerotermux-next.json", manifestJson("zerotermux-rootfs")),
            Entry("rootfs/etc/", dir = true),
        )
        repeat(50) { entries += Entry("tail/f$it", "x".toByteArray()) }
        val archive = tar(entries)
        var membersSeen = 0
        val result = BackupProbe.probe(archive, "none", ElfArchitecture.Arm64) { membersSeen++ }
        assertTrue("expected Distro, got $result", result is BackupInspection.Distro)
        assertTrue(
            "the probe kept reading past the verdict: $membersSeen of ${entries.size}",
            membersSeen < entries.size,
        )
    }

    // ---- the pinned bootstrap archive -------------------------------------------

    private fun bootstrapZip(): File {
        val file = File(work, "bootstrap-${System.nanoTime()}.zip")
        ZipOutputStream(file.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("SYMLINKS.txt"))
            zip.write("bin/real←bin/tool\n".toByteArray())
            zip.closeEntry()
            zip.putNextEntry(ZipEntry(TermuxBootstrap.SECOND_STAGE_SCRIPT))
            zip.write("#!/bin/sh\n".toByteArray())
            zip.closeEntry()
        }
        return file
    }

    private fun bootstrapRelease(zip: File, sha256: String? = null, version: String = "test-bootstrap") =
        TermuxBootstrap.parseRelease(
            """{"version":"$version","files":{"aarch64":{"url":"https://example.com/bootstrap-aarch64.zip","sha256":"${sha256 ?: TermuxBootstrap.sha256Hex(zip)}"}}}""",
        )!!

    @Test
    fun bootstrapArchiveMatchingThePinReadsAsBootstrap() {
        val zip = bootstrapZip()
        val release = bootstrapRelease(zip, version = "bootstrap-2099.01.01-r1")
        val result = BackupProbe.probe(zip, "none", ElfArchitecture.Arm64, bootstrap = release)
        val bootstrap = result as BackupInspection.Bootstrap
        assertEquals("bootstrap-2099.01.01-r1", bootstrap.version)
    }

    @Test
    fun bootstrapArchiveWithWrongChecksumReadsAsMismatch() {
        val zip = bootstrapZip()
        val release = bootstrapRelease(zip, sha256 = "0".repeat(64))
        assertEquals(
            BackupInspection.BootstrapMismatch,
            BackupProbe.probe(zip, "none", ElfArchitecture.Arm64, bootstrap = release),
        )
    }

    @Test
    fun bootstrapShapedFileWithoutAPinFallsThroughToTheTarScan() {
        // No release to check against (the registry did not load): the zip is not a
        // tar, so the ordinary scan reads it as unsupported like any other junk file.
        val zip = bootstrapZip()
        assertEquals(
            BackupInspection.Unsupported,
            BackupProbe.probe(zip, "none", ElfArchitecture.Arm64),
        )
    }
}
