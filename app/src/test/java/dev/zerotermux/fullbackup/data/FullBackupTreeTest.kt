package dev.zerotermux.fullbackup.data

import dev.zerotermux.fullbackup.FullBackupContents
import dev.zerotermux.fullbackup.FullBackupEntry
import dev.zerotermux.fullbackup.FullBackupEntryType
import dev.zerotermux.fullbackup.FullBackupException
import dev.zerotermux.fullbackup.FullBackupFailure
import dev.zerotermux.fullbackup.FullBackupLayout
import dev.zerotermux.fullbackup.FullBackupManifest
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.time.Instant
import java.util.concurrent.CancellationException
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.archivers.tar.TarConstants
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The tree side of a full package: the walker's links, owners and special files, the extra entry
 * types in the archive, the root-owned subtrees through a fake su, the restore refusals and the
 * data switch. The stat source is the JVM's `unix:` view, so these run on Linux and macOS only.
 */
class FullBackupTreeTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val passphrase = "tree test passphrase"
    private val writer = FullBackupWriter(appVersion = "1.1.1", clock = { Instant.parse("2026-12-20T00:00:00Z") })
    private val importer = FullBackupImporter(currentAppVersion = "1.1.1")
    private val exporter = FullBackupExporter(NioStatSource, writer, clock = { Instant.parse("2026-12-20T00:00:00Z") })

    private fun unixOnly() =
        assumeTrue(System.getProperty("os.name").lowercase().let { "linux" in it || "mac" in it })

    private fun ownUid(): Int = Files.getAttribute(temp.root.toPath(), "unix:uid") as Int

    // ---- walker --------------------------------------------------------------

    @Test
    fun `the walker finds files, directories, links and hard links in a stable order`() {
        unixOnly()
        val root = temp.newFolder("tree").toPath()
        Files.createDirectories(root.resolve("a/b"))
        Files.write(root.resolve("a/b/one.txt"), "one".toByteArray())
        Files.createLink(root.resolve("a/two.txt"), root.resolve("a/b/one.txt"))
        Files.createSymbolicLink(root.resolve("sym"), java.nio.file.Paths.get("a/b/one.txt"))
        Files.write(root.resolve("zeta"), ByteArray(5))

        val entries = DataTreeWalker(NioStatSource, ownUid(), "data/").entries(root).toList()
        assertEquals(
            listOf("data/a", "data/a/b", "data/a/b/one.txt", "data/a/two.txt", "data/sym", "data/zeta"),
            entries.map { it.path },
        )
        val link = entries.single { it.path == "data/a/two.txt" }
        assertEquals(FullBackupEntryType.Hardlink, link.type)
        assertEquals("data/a/b/one.txt", link.linkTarget)
        assertEquals(FullBackupEntryType.Symlink, entries.single { it.path == "data/sym" }.type)
        // One inode, counted once.
        val scan = DataTreeWalker(NioStatSource, ownUid(), "data/").scan(root)
        assertEquals(3L + 5L, scan.bytes)
        assertEquals(6, scan.entries)
    }

    @Test
    fun `an entry owned by someone else becomes a root-owned subtree and is not walked`() {
        unixOnly()
        val root = temp.newFolder("owned").toPath()
        Files.createDirectories(root.resolve("files/env/rootfs"))
        Files.write(root.resolve("files/env/rootfs/secret"), "x".toByteArray())
        // Pretend the app is another uid: everything then reads as foreign.
        val scan = DataTreeWalker(NioStatSource, ownUid() + 1, "data/").scan(root)
        assertEquals(listOf("files"), scan.suRoots)
        assertEquals(0, scan.entries)
        val none = DataTreeWalker(NioStatSource, ownUid(), "data/").scan(root)
        assertTrue(none.suRoots.isEmpty())
    }

    @Test
    fun `named pipes and excluded names stay out of a walk and are counted as skipped`() {
        unixOnly()
        val root = temp.newFolder("special").toPath()
        Files.createDirectories(root.resolve("lib"))
        Files.write(root.resolve("lib/x"), ByteArray(1))
        Files.write(root.resolve("keep"), ByteArray(2))
        val made = ProcessBuilder("mkfifo", root.resolve("pipe").toString()).start().waitFor()
        assumeTrue(made == 0)
        val walker = DataTreeWalker(NioStatSource, ownUid(), "data/") { it.substringBefore('/') == "lib" }
        assertEquals(listOf("data/keep"), walker.entries(root).map { it.path }.toList())
        val scan = walker.scan(root)
        assertEquals(1, scan.skipped)
        assertEquals(2L, scan.bytes)
    }

    @Test
    fun `a file whose read bit was removed is archived and its mode comes back`() {
        unixOnly()
        val root = temp.newFolder("placeholder").toPath()
        val file = root.resolve("locked")
        Files.write(file, "content".toByteArray())
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("-w-------"))
        val entry = DataTreeWalker(NioStatSource, ownUid(), "d/").entries(root).single()
        assertEquals(0x080, entry.mode)
        assertArrayEquals("content".toByteArray(), entry.open().use { it.readBytes() })
        assertEquals("-w-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file)))
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"))
    }

    @Test
    fun `a directory whose permissions were removed is walked and its mode comes back`() {
        unixOnly()
        val root = temp.newFolder("closed").toPath()
        val closed = root.resolve("lib")
        Files.createDirectories(closed)
        Files.write(closed.resolve("inner"), "x".toByteArray())
        Files.setPosixFilePermissions(closed, PosixFilePermissions.fromString("---------"))
        try {
            val entries = DataTreeWalker(NioStatSource, ownUid(), "d/").entries(root).toList()
            assertEquals(listOf("d/lib", "d/lib/inner"), entries.map { it.path })
            assertEquals(0, entries[0].mode)
            assertEquals("---------", PosixFilePermissions.toString(Files.getPosixFilePermissions(closed)))
        } finally {
            Files.setPosixFilePermissions(closed, PosixFilePermissions.fromString("rwx------"))
        }
    }

    @Test
    fun `device numbers split the way the kernel packs them`() {
        assertEquals(1, majorOf((1L shl 8) or 3L))
        assertEquals(3, minorOf((1L shl 8) or 3L))
        assertEquals(259, majorOf(259L shl 8))
        assertEquals(0, minorOf(259L shl 8))
    }

    // ---- archive entry types ---------------------------------------------------

    @Test
    fun `hard links, devices and pipes round-trip through the archive and keep their numbers`() {
        val entries = listOf(
            dir("d"),
            fileEntry("d/a", "payload"),
            FullBackupEntry("d/b", FullBackupEntryType.Hardlink, 0x1A4, 0, 0, 1_700_000_000, linkTarget = "d/a"),
            FullBackupEntry("d/null", FullBackupEntryType.CharDevice, 0x1B6, 0, 0, 1_700_000_000, deviceMajor = 1, deviceMinor = 3),
            FullBackupEntry("d/loop0", FullBackupEntryType.BlockDevice, 0x180, 0, 6, 1_700_000_000, deviceMajor = 7, deviceMinor = 300),
            FullBackupEntry("d/fifo", FullBackupEntryType.Fifo, 0x180, 1000, 1000, 1_700_000_000),
        )
        val bytes = ByteArrayOutputStream()
        writer.write(entries.asSequence(), bytes, passphrase, iterations = 1000)
        val seen = ArrayList<TarHeader>()
        FullBackupReader("1.1.1").restore(
            ByteArrayInputStream(bytes.toByteArray()),
            passphrase,
            object : EntrySink {
                override fun accept(header: TarHeader, tar: TarReader) {
                    if (header.type == TarFormat.TYPE_FILE) tar.copyContent(header.size, ByteArrayOutputStream())
                    seen += header
                }

                override fun finish() = Unit
            },
        )
        assertEquals(6, seen.size)
        val link = seen.single { it.path == "d/b" }
        assertEquals(TarFormat.TYPE_HARDLINK, link.type)
        assertEquals("d/a", link.linkTarget)
        val char = seen.single { it.path == "d/null" }
        assertEquals(TarFormat.TYPE_CHAR, char.type)
        assertEquals(1, char.deviceMajor)
        assertEquals(3, char.deviceMinor)
        val block = seen.single { it.path == "d/loop0" }
        assertEquals(TarFormat.TYPE_BLOCK, block.type)
        assertEquals(7, block.deviceMajor)
        assertEquals(300, block.deviceMinor)
        val fifo = seen.single { it.path == "d/fifo" }
        assertEquals(TarFormat.TYPE_FIFO, fifo.type)
        assertEquals(1000, fifo.uid)
        assertEquals(0x180, fifo.mode)
    }

    @Test
    fun `an entry that cannot be a hard link or a device is refused at construction`() {
        try {
            FullBackupEntry("x", FullBackupEntryType.Hardlink, 0x1A4, 0, 0, 0)
            fail("a hard link needs its first name")
        } catch (_: IllegalArgumentException) {
        }
        try {
            FullBackupEntry("x", FullBackupEntryType.Hardlink, 0x1A4, 0, 0, 0, linkTarget = "../up")
            fail("a hard link target must stay inside the archive")
        } catch (_: FullBackupException) {
        }
        try {
            FullBackupEntry("x", FullBackupEntryType.CharDevice, 0x1A4, 0, 0, 0, deviceMajor = -1)
            fail("a device number is not negative")
        } catch (_: IllegalArgumentException) {
        }
    }

    @Test
    fun `the plain restorer links hard links again and refuses devices`() {
        unixOnly()
        val bytes = ByteArrayOutputStream()
        writer.write(
            sequenceOf(
                fileEntry("a", "same"),
                FullBackupEntry("b", FullBackupEntryType.Hardlink, 0x1A4, 0, 0, 1_700_000_000, linkTarget = "a"),
            ),
            bytes, passphrase, iterations = 1000,
        )
        val out = temp.newFolder("linked").toPath()
        FullBackupReader("1.1.1").restore(ByteArrayInputStream(bytes.toByteArray()), passphrase, out, HostTreeAttributes)
        assertTrue(Files.isSameFile(out.resolve("a"), out.resolve("b")))
        assertEquals(2, Files.getAttribute(out.resolve("a"), "unix:nlink") as Int)

        val device = ByteArrayOutputStream()
        writer.write(
            sequenceOf(
                FullBackupEntry("null", FullBackupEntryType.CharDevice, 0x1B6, 0, 0, 1_700_000_000, deviceMajor = 1, deviceMinor = 3),
            ),
            device, passphrase, iterations = 1000,
        )
        try {
            FullBackupReader("1.1.1").restore(ByteArrayInputStream(device.toByteArray()), passphrase, temp.newFolder("dev").toPath(), HostTreeAttributes)
            fail("a device needs root")
        } catch (e: FullBackupException) {
            assertEquals(FullBackupFailure.Damaged, e.failure)
        }
    }

    @Test
    fun `a directory and a file with no permissions restore and keep their times`() {
        unixOnly()
        val bytes = ByteArrayOutputStream()
        writer.write(
            sequenceOf(
                FullBackupEntry("z", FullBackupEntryType.Directory, 0, 0, 0, 1_700_000_100),
                FullBackupEntry("z/f", FullBackupEntryType.File, 0, 0, 0, 1_700_000_200, size = 1, open = { ByteArrayInputStream(byteArrayOf(1)) }),
            ),
            bytes, passphrase, iterations = 1000,
        )
        val out = temp.newFolder("closed-restore").toPath()
        FullBackupReader("1.1.1").restore(ByteArrayInputStream(bytes.toByteArray()), passphrase, out, HostTreeAttributes)
        val dir = out.resolve("z")
        try {
            assertEquals("---------", PosixFilePermissions.toString(Files.getPosixFilePermissions(dir)))
        } finally {
            Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwx------"))
        }
        assertEquals(1_700_000_100L, Files.getLastModifiedTime(dir).toMillis() / 1000)
        assertEquals(1_700_000_200L, Files.getLastModifiedTime(dir.resolve("f")).toMillis() / 1000)
    }

    @Test
    fun `a symbolic link gets its own time back and its target keeps its time`() {
        unixOnly()
        val bytes = ByteArrayOutputStream()
        writer.write(
            sequenceOf(
                fileEntry("it's a file", "x"),
                FullBackupEntry("lnk", FullBackupEntryType.Symlink, 0x1FF, 0, 0, 1_600_000_000, linkTarget = "it's a file"),
            ),
            bytes, passphrase, iterations = 1000,
        )
        val out = temp.newFolder("linktime").toPath()
        FullBackupReader("1.1.1").restore(ByteArrayInputStream(bytes.toByteArray()), passphrase, out, HostTreeAttributes)
        val link = java.nio.file.attribute.FileTime.from(
            Files.getFileAttributeView(out.resolve("lnk"), java.nio.file.attribute.BasicFileAttributeView::class.java, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                .readAttributes().lastModifiedTime().toInstant(),
        )
        assertEquals(1_600_000_000L, link.toMillis() / 1000)
        assertEquals(1_700_000_000L, Files.getLastModifiedTime(out.resolve("it's a file")).toMillis() / 1000)
    }

    @Test
    fun `the su writer collects the links whose times must be set after tar`() {
        val sunk = ByteArrayOutputStream()
        val su = SuTarWriter(sunk)
        val bytes = ByteArrayOutputStream()
        writer.write(
            sequenceOf(FullBackupEntry("a/l", FullBackupEntryType.Symlink, 0x1FF, 0, 0, 1_650_000_000, linkTarget = "x")),
            bytes, passphrase, iterations = 1000,
        )
        FullBackupReader("1.1.1").restore(
            ByteArrayInputStream(bytes.toByteArray()), passphrase,
            object : EntrySink {
                override fun accept(header: TarHeader, tar: TarReader) = su.put(header, tar)
                override fun finish() = su.finish()
            },
        )
        assertEquals(listOf("a/l"), su.links.map { it.path })
        assertEquals(1_650_000_000L, su.links.single().seconds)
        assertArrayEquals(
            "5\u0000a'b\u0000".toByteArray(),
            LinkTimes.records(listOf(LinkTime("a'b", 5))),
        )
    }

    @Test
    fun `a hard link to a name that was never restored is refused`() {
        val bytes = ByteArrayOutputStream()
        writer.write(
            sequenceOf(FullBackupEntry("b", FullBackupEntryType.Hardlink, 0x1A4, 0, 0, 1_700_000_000, linkTarget = "missing")),
            bytes, passphrase, iterations = 1000,
        )
        try {
            FullBackupReader("1.1.1").restore(ByteArrayInputStream(bytes.toByteArray()), passphrase, temp.newFolder("nolink").toPath(), HostTreeAttributes)
            fail("the target does not exist")
        } catch (e: FullBackupException) {
            assertEquals(FullBackupFailure.Damaged, e.failure)
        }
    }

    // ---- su tar --------------------------------------------------------------

    @Test
    fun `tar output from su converts to entries with owners, links, devices and a long name`() {
        val long = "d".repeat(70) + "/" + "e".repeat(70) + "/file"
        val tar = suTar {
            dir("rootfs", 0x1ED)
            file("rootfs/etc", "root data", 0x1A4, 1000)
            hardlink("rootfs/etc2", "rootfs/etc")
            special("rootfs/dev-null", TarConstants.LF_CHR, 1, 3)
            special("rootfs/pipe", TarConstants.LF_FIFO, 0, 0)
            file("rootfs/$long", "z", 0x1A4, 0)
        }
        val read = ArrayList<FullBackupEntry>()
        val contents = HashMap<String, String>()
        for (entry in readSuTar(ByteArrayInputStream(tar), "data/files/")) {
            if (entry.type == FullBackupEntryType.File) contents[entry.path] = entry.open().use { String(it.readBytes()) }
            read += entry
        }
        assertEquals(6, read.size)
        assertEquals("data/files/rootfs", read[0].path)
        assertEquals(FullBackupEntryType.Directory, read[0].type)
        val file = read.single { it.path == "data/files/rootfs/etc" }
        assertEquals(1000, file.uid)
        assertEquals("root data", contents[file.path])
        assertEquals("data/files/rootfs/etc", read.single { it.path == "data/files/rootfs/etc2" }.linkTarget)
        val dev = read.single { it.type == FullBackupEntryType.CharDevice }
        assertEquals(1, dev.deviceMajor)
        assertEquals(3, dev.deviceMinor)
        assertEquals(FullBackupEntryType.Fifo, read.single { it.path.endsWith("/pipe") }.type)
        assertTrue(read.any { it.path.endsWith(long) })
    }

    @Test
    fun `the su writer produces a tar a standard reader reads back, long names and special files included`() {
        val long = "x".repeat(110) + "/y"
        val bytes = ByteArrayOutputStream()
        writer.write(
            sequenceOf(
                FullBackupEntry("root", FullBackupEntryType.Directory, 0x1ED, 0, 0, 1_700_000_000),
                FullBackupEntry(
                    "root/a", FullBackupEntryType.File, 0x1A4, 1000, 1001, 1_700_000_000,
                    size = 4, open = { ByteArrayInputStream("abcd".toByteArray()) },
                ),
                FullBackupEntry("root/b", FullBackupEntryType.Hardlink, 0x1A4, 1000, 1001, 1_700_000_000, linkTarget = "root/a"),
                FullBackupEntry("root/c", FullBackupEntryType.CharDevice, 0x1B6, 0, 0, 1_700_000_000, deviceMajor = 4, deviceMinor = 64),
                FullBackupEntry("root/d", FullBackupEntryType.Fifo, 0x180, 0, 0, 1_700_000_000),
                FullBackupEntry("root/$long", FullBackupEntryType.Symlink, 0x1FF, 0, 0, 1_700_000_000, linkTarget = "../a"),
            ),
            bytes, passphrase, iterations = 1000,
        )
        val sunk = ByteArrayOutputStream()
        val su = SuTarWriter(sunk)
        FullBackupReader("1.1.1").restore(
            ByteArrayInputStream(bytes.toByteArray()),
            passphrase,
            object : EntrySink {
                override fun accept(header: TarHeader, tar: TarReader) = su.put(header, tar)
                override fun finish() = su.finish()
            },
        )
        TarArchiveInputStream(ByteArrayInputStream(sunk.toByteArray())).use { tar ->
            val found = HashMap<String, TarArchiveEntry>()
            while (true) {
                val entry = tar.nextEntry ?: break
                found[entry.name.removeSuffix("/")] = entry
                if (entry.size > 0L) assertEquals("abcd", String(tar.readBytes()))
            }
            assertEquals(6, found.size)
            assertEquals(1000L, found.getValue("root/a").longUserId)
            assertEquals(1001L, found.getValue("root/a").longGroupId)
            assertEquals(0x1A4, found.getValue("root/a").mode and 0xFFF)
            assertTrue(found.getValue("root/b").isLink)
            assertEquals("root/a", found.getValue("root/b").linkName)
            assertTrue(found.getValue("root/c").isCharacterDevice)
            assertEquals(4, found.getValue("root/c").devMajor)
            assertEquals(64, found.getValue("root/c").devMinor)
            assertTrue(found.getValue("root/d").isFIFO)
            assertEquals("../a", found.getValue("root/$long").linkName)
        }
    }

    // ---- export and import end to end -----------------------------------------

    @Test
    fun `an export and an import carry app files, shared storage and root-owned subtrees`() {
        unixOnly()
        val data = temp.newFolder("data").toPath()
        Files.createDirectories(data.resolve("files"))
        Files.write(data.resolve("files/own"), "mine".toByteArray())
        Files.createDirectories(data.resolve("lib"))
        Files.write(data.resolve("lib/skip"), "x".toByteArray())
        val external = temp.newFolder("external").toPath()
        Files.write(external.resolve("note"), "shared".toByteArray())
        val rootTar = suTar {
            dir("files", 0x1ED)
            file("files/etc", "root content", 0x1A4, 5)
            hardlink("files/etc2", "files/etc")
        }
        // The app uid is wrong on purpose, so the whole data tree reads as root-owned.
        val sources = FullBackupSources(
            packageName = "dev.zerotermux", appVersion = "1.1.1", appUid = ownUid() + 1,
            dataDir = data, dataExcludes = setOf("lib", "full-backup"),
            externalDir = external, externalExcludes = setOf("full-backup"),
            contents = FullBackupContents(2, 3, 4, 5, 0), secretsJson = "{\"k\":1}".toByteArray(),
            su = FakeSuSource(rootTar),
        )
        val plan = exporter.plan(sources)
        assertEquals(listOf("data/files"), plan.manifest.suRoots)
        assertEquals(2, plan.manifest.contents.environments)
        val out = ByteArrayOutputStream()
        val progress = ArrayList<Pair<Long, Long>>()
        exporter.write(sources, plan, out, passphrase, { done, total -> progress += done to total }, { false })
        assertTrue(progress.isNotEmpty())

        val stagingData = temp.newFolder("sd").toPath()
        val stagingExternal = temp.newFolder("se").toPath()
        val sink = FakeSuSink()
        val restored = importer.restore(
            ByteArrayInputStream(out.toByteArray()), passphrase, stagingData, stagingExternal, FakeSuSinkFactory(sink),
            HostTreeAttributes,
            checks = { },
            dataReserved = setOf("lib", "full-backup"), externalReserved = setOf("full-backup"),
            onProgress = { }, isCancelled = { false },
        )
        assertEquals("{\"k\":1}", String(restored.secretsJson!!))
        assertEquals("shared", String(Files.readAllBytes(stagingExternal.resolve("note"))))
        assertFalse(Files.exists(stagingData.resolve("lib")))
        assertTrue(sink.finished)
        assertEquals(listOf("files", "files/etc", "files/etc2"), sink.names)
    }

    @Test
    fun `an excluded relative path stays out of the package and cannot be planted by one`() {
        unixOnly()
        val data = temp.newFolder("relx").toPath()
        Files.createDirectories(data.resolve("files"))
        Files.write(data.resolve("files/pending"), "uri".toByteArray())
        Files.write(data.resolve("files/keep"), "k".toByteArray())
        val sources = FullBackupSources(
            "dev.zerotermux", "1.1.1", ownUid(), data, setOf("files/pending"), null, emptySet(),
            FullBackupContents(0, 0, 0, 0, 0), null, null,
        )
        val plan = exporter.plan(sources)
        val out = ByteArrayOutputStream()
        exporter.write(sources, plan, out, passphrase, { _, _ -> }, { false })
        val staging = temp.newFolder("relx-restore").toPath()
        importer.restore(
            ByteArrayInputStream(out.toByteArray()), passphrase, staging, null, null, HostTreeAttributes, checks = { },
            dataReserved = emptySet(), externalReserved = emptySet(), onProgress = { }, isCancelled = { false },
        )
        assertTrue(Files.exists(staging.resolve("files/keep")))
        assertFalse(Files.exists(staging.resolve("files/pending")))
        // A package that carries it anyway is refused.
        val planted = packageOf(manifest(), listOf(dir("data/files"), fileEntry("data/files/pending", "x")))
        try {
            importer.restore(
                ByteArrayInputStream(planted), passphrase, temp.newFolder("relx-planted").toPath(), null, null, HostTreeAttributes, checks = { },
                dataReserved = setOf("files/pending"), externalReserved = emptySet(), onProgress = { }, isCancelled = { false },
            )
            fail("planted")
        } catch (e: FullBackupException) {
            assertEquals(FullBackupFailure.UnsafeEntry, e.failure)
        }
    }

    @Test
    fun `an import with root data and no su is refused before anything is written`() {
        val package_ = packageOf(manifest(suRoots = listOf("data/files")), listOf(fileEntry("data/files/x", "1")))
        val staging = temp.newFolder("nosu").toPath()
        try {
            importer.restore(
                ByteArrayInputStream(package_), passphrase, staging, null, null, HostTreeAttributes, checks = { },
                dataReserved = emptySet(), externalReserved = emptySet(), onProgress = { }, isCancelled = { false },
            )
            fail("root is needed")
        } catch (_: FullBackupRestoreNeedsRoot) {
        }
        assertEquals(0, staging.toFile().list()!!.size)
    }

    @Test
    fun `the space check runs on the manifest, before any file is written`() {
        val package_ = packageOf(manifest(dataBytes = 5000), listOf(fileEntry("data/x", "1")))
        val staging = temp.newFolder("space").toPath()
        try {
            importer.restore(
                ByteArrayInputStream(package_), passphrase, staging, null, null,
                HostTreeAttributes,
                checks = { throw FullBackupSpaceException(it.dataBytes, 10) },
                dataReserved = emptySet(), externalReserved = emptySet(), onProgress = { }, isCancelled = { false },
            )
            fail("space")
        } catch (e: FullBackupSpaceException) {
            assertEquals(5000L, e.needed)
            assertEquals(10L, e.available)
        }
        assertEquals(0, staging.toFile().list()!!.size)
    }

    @Test
    fun `a package that writes a reserved name or has no manifest is refused`() {
        val reserved = packageOf(manifest(), listOf(dir("data/lib"), fileEntry("data/lib/evil", "x")))
        val staging = temp.newFolder("reserved").toPath()
        try {
            importer.restore(
                ByteArrayInputStream(reserved), passphrase, staging, null, null, HostTreeAttributes, checks = { },
                dataReserved = setOf("lib"), externalReserved = emptySet(), onProgress = { }, isCancelled = { false },
            )
            fail("lib is the platform's")
        } catch (e: FullBackupException) {
            assertEquals(FullBackupFailure.UnsafeEntry, e.failure)
        }
        assertFalse(Files.exists(staging.resolve("lib")))

        val noManifest = ByteArrayOutputStream()
        writer.write(sequenceOf(fileEntry("data/x", "1")), noManifest, passphrase, iterations = 1000)
        try {
            importer.restore(
                ByteArrayInputStream(noManifest.toByteArray()), passphrase, temp.newFolder("nm").toPath(), null, null,
                HostTreeAttributes,
                checks = { },
                dataReserved = emptySet(), externalReserved = emptySet(), onProgress = { }, isCancelled = { false },
            )
            fail("no manifest")
        } catch (e: FullBackupException) {
            assertEquals(FullBackupFailure.Damaged, e.failure)
        }
    }

    @Test
    fun `a cancel stops an export between entries and an import between entries`() {
        unixOnly()
        val data = temp.newFolder("cdata").toPath()
        repeat(20) { Files.write(data.resolve("f$it"), ByteArray(1000)) }
        val sources = FullBackupSources(
            "dev.zerotermux", "1.1.1", ownUid(), data, emptySet(), null, emptySet(),
            FullBackupContents(0, 0, 0, 0, 0), null, null,
        )
        val plan = exporter.plan(sources)
        var calls = 0
        try {
            exporter.write(sources, plan, ByteArrayOutputStream(), passphrase, { _, _ -> }, { ++calls > 5 })
            fail("export should stop")
        } catch (_: CancellationException) {
        }

        val package_ = packageOf(manifest(), (0 until 10).map { fileEntry("data/f$it", "x") })
        var seen = 0
        try {
            importer.restore(
                ByteArrayInputStream(package_), passphrase, temp.newFolder("cs").toPath(), null, null, HostTreeAttributes, checks = { },
                dataReserved = emptySet(), externalReserved = emptySet(), onProgress = { }, isCancelled = { ++seen > 4 },
            )
            fail("import should stop")
        } catch (_: CancellationException) {
        }
    }

    @Test
    fun `a tar failure after the entries surfaces from the export`() {
        unixOnly()
        val source = object : SuArchiveSource {
            override fun estimateBytes(base: Path, roots: List<String>): Long? = 10
            override fun open(base: Path, roots: List<String>) = object : SuArchive {
                override val input: InputStream = ByteArrayInputStream(suTar { dir("a", 0x1ED) })
                override fun finish() = throw IOException("tar exited 1")
                override fun close() = Unit
            }
        }
        val data = temp.newFolder("tarfail").toPath()
        Files.createDirectories(data.resolve("a"))
        val sources = FullBackupSources(
            "dev.zerotermux", "1.1.1", ownUid() + 1, data, emptySet(), null, emptySet(),
            FullBackupContents(0, 0, 0, 0, 0), null, source,
        )
        val plan = exporter.plan(sources)
        try {
            exporter.write(sources, plan, ByteArrayOutputStream(), passphrase, { _, _ -> }, { false })
            fail("the tar failure must fail the export")
        } catch (e: IOException) {
            assertEquals("tar exited 1", e.message)
        }
    }

    @Test
    fun `an export that needs root and has no su stops before it writes`() {
        unixOnly()
        val data = temp.newFolder("needroot").toPath()
        Files.createDirectories(data.resolve("a"))
        val sources = FullBackupSources(
            "dev.zerotermux", "1.1.1", ownUid() + 1, data, emptySet(), null, emptySet(),
            FullBackupContents(0, 0, 0, 0, 0), null, null,
        )
        val plan = exporter.plan(sources)
        assertTrue(plan.needsRoot)
        val out = ByteArrayOutputStream()
        try {
            exporter.write(sources, plan, out, passphrase, { _, _ -> }, { false })
            fail("needs su")
        } catch (_: FullBackupNeedsRoot) {
        }
        assertEquals(0, out.size())
    }

    @Test
    fun `inspect reads the manifest with the right passphrase and refuses a wrong one`() {
        val package_ = packageOf(
            manifest(contents = FullBackupContents(3, 4, 5, 6, 0)),
            listOf(fileEntry("data/x", "1")),
        )
        val inspection = importer.inspect(ByteArrayInputStream(package_), passphrase)
        assertEquals(3, inspection.manifest.contents.environments)
        assertEquals(4, inspection.manifest.contents.plugins)
        try {
            importer.inspect(ByteArrayInputStream(package_), "wrong")
            fail("wrong passphrase")
        } catch (e: FullBackupException) {
            assertEquals(FullBackupFailure.WrongPassphrase, e.failure)
        }
    }

    @Test
    fun `a manifest that names a root outside the data directory or an unsafe path is refused`() {
        val base = String(manifest(suRoots = listOf("data/x")).toJson())
        try {
            FullBackupManifest.parse(base.replace("data/x", "external/x").toByteArray())
            fail("root outside data")
        } catch (e: FullBackupException) {
            assertEquals(FullBackupFailure.Damaged, e.failure)
        }
        try {
            FullBackupManifest.parse(base.replace("data/x", "data/../x").toByteArray())
            fail("unsafe")
        } catch (e: FullBackupException) {
            assertEquals(FullBackupFailure.UnsafeEntry, e.failure)
        }
        try {
            FullBackupManifest.parse("{}".toByteArray())
            fail("unknown format")
        } catch (e: FullBackupException) {
            assertEquals(FullBackupFailure.Damaged, e.failure)
        }
        val roundTrip = FullBackupManifest.parse(manifest(suRoots = listOf("data/x"), dataBytes = 7).toJson())
        assertEquals(listOf("data/x"), roundTrip.suRoots)
        assertEquals(7L, roundTrip.dataBytes)
    }

    // ---- switching the data in -------------------------------------------------

    @Test
    fun `the switch replaces staged children, removes the ones the package lacks and keeps reserved names`() {
        unixOnly()
        val live = temp.newFolder("live").toPath()
        val root = SwapRoot(live, keep = setOf("lib", "code_cache"))
        for (name in listOf("files", "shared_prefs", "databases", "lib", "code_cache")) {
            Files.createDirectories(live.resolve(name))
            Files.write(live.resolve("$name/old.txt"), name.toByteArray())
        }
        Files.createDirectories(root.staging.resolve("files"))
        Files.write(root.staging.resolve("files/new.txt"), "new".toByteArray())
        Files.createDirectories(root.staging.resolve("shared_prefs"))
        Files.write(root.staging.resolve("shared_prefs/new.xml"), "new".toByteArray())

        val swap = DataSwap(listOf(root))
        swap.writeJournal()
        assertTrue(swap.hasJournal())
        assertTrue(swap.run())
        swap.complete()
        assertFalse(swap.hasJournal())

        assertEquals("new", String(Files.readAllBytes(live.resolve("files/new.txt"))))
        assertFalse(Files.exists(live.resolve("files/old.txt")))
        assertFalse("directories the package lacks are removed", Files.exists(live.resolve("databases")))
        assertEquals("lib", String(Files.readAllBytes(live.resolve("lib/old.txt"))))
        assertEquals("code_cache", String(Files.readAllBytes(live.resolve("code_cache/old.txt"))))
        assertEquals("files", String(Files.readAllBytes(root.old.resolve("files/old.txt"))))
        assertEquals("databases", String(Files.readAllBytes(root.old.resolve("databases/old.txt"))))
    }

    @Test
    fun `the switch resumes from a kill point and a second run changes nothing`() {
        unixOnly()
        val live = temp.newFolder("resume").toPath()
        val root = SwapRoot(live)
        Files.createDirectories(live.resolve("files"))
        Files.write(live.resolve("files/old.txt"), "old".toByteArray())
        Files.createDirectories(root.staging.resolve("files"))
        Files.write(root.staging.resolve("files/new.txt"), "new".toByteArray())
        val swap = DataSwap(listOf(root))
        swap.writeJournal()

        // Killed after the old data moved aside and before the staged copy moved in.
        Files.createDirectories(root.old)
        Files.move(live.resolve("files"), root.old.resolve("files"))
        assertTrue(swap.run())
        assertEquals("new", String(Files.readAllBytes(live.resolve("files/new.txt"))))
        // Killed after everything: the same journal runs again and finds nothing to do.
        assertTrue(swap.run())
        assertEquals("new", String(Files.readAllBytes(live.resolve("files/new.txt"))))
        assertEquals("old", String(Files.readAllBytes(root.old.resolve("files/old.txt"))))
    }

    @Test
    fun `a root that is not available keeps its part in the journal for the next start`() {
        unixOnly()
        val data = temp.newFolder("rd").toPath()
        val external = temp.newFolder("re").toPath()
        val rootData = SwapRoot(data)
        val rootExternal = SwapRoot(external)
        Files.createDirectories(rootData.staging.resolve("files"))
        Files.createDirectories(rootExternal.staging.resolve("files"))
        Files.write(rootExternal.staging.resolve("files/e.txt"), "e".toByteArray())
        val swap = DataSwap(listOf(rootData, rootExternal))
        swap.writeJournal()
        assertFalse(swap.run(available = { it == 0 }))
        assertTrue(Files.exists(rootData.live.resolve("files")))
        assertFalse(Files.exists(external.resolve("files")))
        assertTrue(swap.hasJournal())
        // A start that still has no external root keeps the part; the next one with it finishes.
        assertFalse(DataSwap(listOf(rootData)).run())
        assertTrue(swap.run())
        assertEquals("e", String(Files.readAllBytes(external.resolve("files/e.txt"))))
    }

    @Test
    fun `only a chroot rootfs keeps the owners the package recorded`() {
        assertTrue(keepsRecordedOwner("files/environments/5/rootfs"))
        assertFalse(keepsRecordedOwner("files/environments/5/.root-used"))
        assertFalse(keepsRecordedOwner("files/plugin-data/p/hooks.log"))
        assertFalse(keepsRecordedOwner("files/environments/5/rootfs/etc"))
        assertFalse(keepsRecordedOwner("files/environments/5/rootfs2"))
    }

    @Test
    fun `no journal means nothing to switch`() {
        val root = SwapRoot(temp.newFolder("nj").toPath())
        assertFalse(DataSwap(listOf(root)).hasJournal())
    }

    // ---- helpers -------------------------------------------------------------

    private fun manifest(
        suRoots: List<String> = emptyList(),
        dataBytes: Long = 0,
        contents: FullBackupContents = FullBackupContents(1, 1, 1, 1, 0),
    ) = FullBackupManifest(
        "dev.zerotermux", 10100, "1.1.1", "2026-12-20T00:00:00Z", contents, dataBytes, 0, suRoots, hasSecrets = false,
    )

    private fun packageOf(manifest: FullBackupManifest, entries: List<FullBackupEntry>): ByteArray {
        val out = ByteArrayOutputStream()
        writer.write(
            sequence {
                yield(blob(FullBackupLayout.MANIFEST, manifest.toJson()))
                yieldAll(entries)
            },
            out, passphrase, iterations = 1000,
        )
        return out.toByteArray()
    }

    private fun blob(path: String, bytes: ByteArray) = FullBackupEntry(
        path, FullBackupEntryType.File, 0x180, 0, 0, 1_700_000_000,
        size = bytes.size.toLong(), open = { ByteArrayInputStream(bytes) },
    )

    private fun fileEntry(path: String, text: String) = blob(path, text.toByteArray())

    private fun dir(path: String) = FullBackupEntry(path, FullBackupEntryType.Directory, 0x1ED, 0, 0, 1_700_000_000)

    private class SuTarBuilder {
        private val out = ByteArrayOutputStream()
        private val tar = TarArchiveOutputStream(out).also { it.setLongFileMode(TarArchiveOutputStream.LONGFILE_GNU) }

        fun dir(name: String, mode: Int) {
            tar.putArchiveEntry(TarArchiveEntry("$name/").also { it.mode = mode })
            tar.closeArchiveEntry()
        }

        fun file(name: String, text: String, mode: Int, uid: Int) {
            val bytes = text.toByteArray()
            tar.putArchiveEntry(
                TarArchiveEntry(name).also {
                    it.size = bytes.size.toLong()
                    it.mode = mode
                    it.userId = uid
                },
            )
            tar.write(bytes)
            tar.closeArchiveEntry()
        }

        fun hardlink(name: String, target: String) {
            tar.putArchiveEntry(TarArchiveEntry(name, TarConstants.LF_LINK).also { it.linkName = target })
            tar.closeArchiveEntry()
        }

        fun special(name: String, flag: Byte, major: Int, minor: Int) {
            tar.putArchiveEntry(
                TarArchiveEntry(name, flag).also {
                    it.devMajor = major
                    it.devMinor = minor
                },
            )
            tar.closeArchiveEntry()
        }

        fun finish(): ByteArray {
            tar.finish()
            return out.toByteArray()
        }
    }

    private fun suTar(block: SuTarBuilder.() -> Unit): ByteArray = SuTarBuilder().also(block).finish()

    private class FakeSuSource(private val tar: ByteArray) : SuArchiveSource {
        override fun estimateBytes(base: Path, roots: List<String>): Long? = tar.size.toLong()
        override fun open(base: Path, roots: List<String>): SuArchive = object : SuArchive {
            override val input: InputStream = ByteArrayInputStream(tar)
            override fun finish() = Unit
            override fun close() = Unit
        }
    }

    private class FakeSuSink : SuArchiveSink {
        val bytes = ByteArrayOutputStream()
        var finished = false
        val names: List<String>
            get() = TarArchiveInputStream(ByteArrayInputStream(bytes.toByteArray())).let { tar ->
                generateSequence { tar.nextEntry }.map { it.name.removeSuffix("/") }.toList()
            }
        override val output: OutputStream get() = bytes
        override fun finish() {
            finished = true
        }

        override fun abort() = Unit
    }

    private class FakeSuSinkFactory(private val sink: FakeSuSink) : SuArchiveSinkFactory {
        val linkTimes = ArrayList<LinkTime>()
        override fun openSink(base: Path, roots: List<String>): SuArchiveSink = sink
        override fun setLinkTimes(base: Path, links: List<LinkTime>) {
            linkTimes += links
        }
    }
}
