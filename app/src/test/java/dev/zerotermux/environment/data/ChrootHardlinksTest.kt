package dev.zerotermux.environment.data

import java.io.File
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.LinkOption
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import dev.zerotermux.runtime.ZtRootHost

/**
 * The chroot first-start hardlink restore: a link2symlink group on disk becomes real hard
 * links once the planned operations run — every name shares one inode with the right link
 * count and no `.l2s.` machinery is left. The operations go to the real `ztroot relink`
 * built for the host, where link(2) is permitted.
 */
class ChrootHardlinksTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private fun assumePosix() {
        assumeTrue(
            "symlinks need a POSIX filesystem",
            FileSystems.getDefault().supportedFileAttributeViews().contains("posix"),
        )
    }

    private fun link(path: File, target: String) {
        path.parentFile?.mkdirs()
        Files.createSymbolicLink(path.toPath(), File(target).toPath())
    }

    /**
     * Writes the on-disk shape the unpacker and PRoot produce for one group: [names] are
     * symlinks to the indirection `.l2s.<base>0001`, which points at the backing file
     * `.l2s.<base>0001.<count>` holding [content].
     */
    private fun writeGroup(rootfs: File, dir: String, base: String, names: List<String>, content: String) {
        val canonical = rootfs.canonicalFile.toPath().toString()
        val indirection = File(rootfs, "$dir/.l2s.$base" + "0001")
        val backing = File(rootfs, "$dir/.l2s.$base" + "0001." + names.size.toString().padStart(4, '0'))
        backing.parentFile?.mkdirs()
        backing.writeText(content)
        Files.createSymbolicLink(indirection.toPath(), File("$canonical/$dir/.l2s.$base" + "0001." + names.size.toString().padStart(4, '0')).toPath())
        names.forEach { name ->
            link(File(rootfs, "$dir/$name"), "$canonical/$dir/.l2s.$base" + "0001")
        }
    }

    private fun runScript(rootfs: File, operations: List<ChrootHardlinks.Operation> = ChrootHardlinks.plan(rootfs)) {
        val list = File(temporaryFolder.root, "relink-${System.nanoTime()}.list")
        list.writeBytes(ChrootHardlinks.encode(operations))
        val result = ZtRootHost.run(listOf("relink", list.absolutePath))
        assertEquals("relink failed: ${result.stderr}", 0, result.exitCode)
    }

    /** The operations as text, for asserting which paths they name. */
    private fun render(operations: List<ChrootHardlinks.Operation>): String = operations.joinToString("\n") {
        when (it) {
            is ChrootHardlinks.Operation.Link -> "link ${it.backing} ${it.member}"
            is ChrootHardlinks.Operation.Remove -> "remove ${it.path}"
        }
    }

    private fun nlink(path: File): Int =
        (Files.getAttribute(path.toPath(), "unix:nlink") as Number).toInt()

    @Test
    fun link2SymlinkGroupBecomesRealHardlinks() {
        assumePosix()
        val rootfs = temporaryFolder.newFolder("rootfs")
        // perl + perl5.40.1 style group: two names, one backing file.
        writeGroup(rootfs, "usr/bin", "perl", listOf("perl", "perl5.40.1"), "perl-binary")

        runScript(rootfs)

        val perl = File(rootfs, "usr/bin/perl")
        val perl2 = File(rootfs, "usr/bin/perl5.40.1")
        assertTrue(Files.isRegularFile(perl.toPath(), LinkOption.NOFOLLOW_LINKS))
        assertTrue(Files.isRegularFile(perl2.toPath(), LinkOption.NOFOLLOW_LINKS))
        assertTrue("names must share one inode", Files.isSameFile(perl.toPath(), perl2.toPath()))
        assertEquals("perl-binary", perl.readText())
        assertEquals(2, nlink(perl))
        assertEquals(2, nlink(perl2))
        // No .l2s. machinery survives.
        File(rootfs, "usr/bin").listFiles { f -> f.name.startsWith(".l2s.") }!!.isEmpty()
    }

    @Test
    fun groupAcrossDirectoriesRestoresEveryName() {
        assumePosix()
        val rootfs = temporaryFolder.newFolder("rootfs")
        // a/x, b/y, c/z share a/x's backing file — members may live in other directories.
        val canonical = rootfs.canonicalFile.toPath().toString()
        val backing = File(rootfs, "a/.l2s.x0001.0003")
        backing.parentFile?.mkdirs()
        backing.writeText("data")
        Files.createSymbolicLink(
            File(rootfs, "a/.l2s.x0001").toPath(),
            File("$canonical/a/.l2s.x0001.0003").toPath(),
        )
        listOf("a/x", "b/y", "c/z").forEach { name ->
            link(File(rootfs, name), "$canonical/a/.l2s.x0001")
        }

        runScript(rootfs)

        val names = listOf("a/x", "b/y", "c/z").map { File(rootfs, it) }
        names.forEach {
            assertTrue(it.path, Files.isRegularFile(it.toPath(), LinkOption.NOFOLLOW_LINKS))
            assertEquals("data", it.readText())
            assertEquals(3, nlink(it))
        }
        assertTrue(Files.isSameFile(names[0].toPath(), names[2].toPath()))
        File(rootfs, "a").listFiles { f -> f.name.startsWith(".l2s.") }!!.isEmpty()
    }

    @Test
    fun countSuffixIsNotConsulted() {
        assumePosix()
        val rootfs = temporaryFolder.newFolder("rootfs")
        // The backing claims 3 names but only 2 member links exist: the count suffix is
        // PRoot's bookkeeping, so the scanned members are still all restored.
        writeGroup(rootfs, "bin", "tool", listOf("tool", "tool2"), "elf")
        val canonical = rootfs.canonicalFile.toPath().toString()
        val oldBacking = File(rootfs, "bin/.l2s.tool0001.0002")
        val newBacking = File(rootfs, "bin/.l2s.tool0001.0003")
        assertTrue(oldBacking.renameTo(newBacking))
        Files.delete(File(rootfs, "bin/.l2s.tool0001").toPath())
        Files.createSymbolicLink(
            File(rootfs, "bin/.l2s.tool0001").toPath(),
            File("$canonical/bin/.l2s.tool0001.0003").toPath(),
        )

        runScript(rootfs)

        val tool = File(rootfs, "bin/tool")
        val tool2 = File(rootfs, "bin/tool2")
        assertTrue(Files.isRegularFile(tool.toPath(), LinkOption.NOFOLLOW_LINKS))
        assertTrue(Files.isRegularFile(tool2.toPath(), LinkOption.NOFOLLOW_LINKS))
        assertTrue(Files.isSameFile(tool.toPath(), tool2.toPath()))
        assertEquals("elf", tool.readText())
        assertEquals(2, nlink(tool))
        File(rootfs, "bin").listFiles { f -> f.name.startsWith(".l2s.") }!!.isEmpty()
    }

    @Test
    fun interruptedRunLeavesOnlyTheDanglingIndirectionToClean() {
        assumePosix()
        val rootfs = temporaryFolder.newFolder("rootfs")
        writeGroup(rootfs, "bin", "tool", listOf("tool", "tool2"), "elf")

        // The last operation removes the indirection; running everything before it
        // leaves exactly the crash state the rescan must repair: members already hard
        // links, backing name gone, indirection dangling.
        val operations = ChrootHardlinks.plan(rootfs)
        runScript(rootfs, operations.dropLast(1))

        val tool = File(rootfs, "bin/tool")
        assertTrue(Files.isRegularFile(tool.toPath(), LinkOption.NOFOLLOW_LINKS))
        assertEquals(2, nlink(tool))
        assertTrue(Files.isSymbolicLink(File(rootfs, "bin/.l2s.tool0001").toPath()))

        // The rescan emits only the indirection's removal; running it finishes the job.
        val indirection = rootfs.toPath().toAbsolutePath().normalize().resolve("bin/.l2s.tool0001")
        val second = listOf<ChrootHardlinks.Operation>(ChrootHardlinks.Operation.Remove(indirection))
        assertEquals(second, ChrootHardlinks.plan(rootfs))
        runScript(rootfs, second)
        File(rootfs, "bin").listFiles { f -> f.name.startsWith(".l2s.") }!!.isEmpty()
    }

    @Test
    fun leftoverMachineryIsRemovedButUnproducedFormsAreLeft() {
        assumePosix()
        val rootfs = temporaryFolder.newFolder("rootfs")
        writeGroup(rootfs, "bin", "tool", listOf("tool", "tool2"), "elf")
        // Orphans on disk: a dangling indirection with no backing and no members — the
        // one leftover form an interrupted restore can leave — and a backing file with
        // no indirection, which this script never produces and so is left alone.
        File(rootfs, "bin/.l2s.orphan0001.0002").apply {
            parentFile.mkdirs()
            writeText("orphan")
        }
        link(
            File(rootfs, "bin/.l2s.dead0001"),
            rootfs.canonicalFile.toPath().resolve("bin/.l2s.dead0001.0002").toString(),
        )

        runScript(rootfs)

        assertEquals("elf", File(rootfs, "bin/tool").readText())
        assertTrue(Files.isSameFile(File(rootfs, "bin/tool").toPath(), File(rootfs, "bin/tool2").toPath()))
        listOf(".l2s.tool0001", ".l2s.tool0001.0002", ".l2s.dead0001")
            .forEach { name ->
                assertFalse("$name should be gone", File(rootfs, "bin/$name").exists())
            }
        assertTrue("unreferenced backing is not this script's leftover", File(rootfs, "bin/.l2s.orphan0001.0002").isFile)
    }

    @Test
    fun unreadableDirectoriesAreSkippedNotFatal() {
        assumePosix()
        val rootfs = temporaryFolder.newFolder("rootfs")
        writeGroup(rootfs, "bin", "tool", listOf("tool", "tool2"), "elf")
        // A directory the process cannot list — what a root-owned 0700 entry is to the app
        // after the ownership restore — must be skipped, not abort the whole scan.
        val sealed = File(rootfs, "root/inner")
        sealed.mkdirs()
        Files.setPosixFilePermissions(sealed.parentFile!!.toPath(), emptySet())
        try {
            val operations = ChrootHardlinks.plan(rootfs)
            assertTrue(render(operations).contains("bin/tool"))
            runScript(rootfs, operations)
            assertTrue(Files.isRegularFile(File(rootfs, "bin/tool").toPath(), LinkOption.NOFOLLOW_LINKS))
        } finally {
            Files.setPosixFilePermissions(
                sealed.parentFile!!.toPath(),
                java.nio.file.attribute.PosixFilePermissions.fromString("rwxr-xr-x"),
            )
        }
    }

    @Test
    fun mountedDirectoriesAreNotScanned() {
        assumePosix()
        val rootfs = temporaryFolder.newFolder("rootfs")
        writeGroup(rootfs, "bin", "tool", listOf("tool", "tool2"), "elf")
        // A bind mount inside the rootfs — /sdcard or a leaked plugin directory —
        // holds another filesystem's files; scanning it could emit ln/rm lines
        // against files that are not the environment's.
        val mounted = File(rootfs, "mnt/foreign")
        writeGroup(rootfs, "mnt/foreign", "alien", listOf("alien1", "alien2"), "not-ours")

        val script = render(
            ChrootHardlinks.plan(
                rootfs,
                setOf(mounted.canonicalPath, File(rootfs, "mnt").canonicalPath),
            ),
        )

        assertTrue(script.contains("bin/tool"))
        assertFalse(script.contains("alien"))
        assertFalse(script.contains("mnt/foreign"))
        // The mounted tree is left completely alone.
        assertTrue(Files.isSymbolicLink(File(mounted, ".l2s.alien0001").toPath()))
    }

    @Test
    fun ordinarySymlinksAndFilesAreUntouched() {
        assumePosix()
        val rootfs = temporaryFolder.newFolder("rootfs")
        File(rootfs, "bin").mkdirs()
        File(rootfs, "bin/busybox").writeText("elf")
        link(File(rootfs, "bin/sh"), "busybox")
        link(File(rootfs, "lib"), "usr/lib")
        File(rootfs, "usr/lib").mkdirs()
        File(rootfs, "plain").writeText("x")

        assertTrue(ChrootHardlinks.plan(rootfs).isEmpty())
        assertTrue(Files.isSymbolicLink(File(rootfs, "bin/sh").toPath()))
        assertEquals("busybox", Files.readSymbolicLink(File(rootfs, "bin/sh").toPath()).toString())
    }
}
