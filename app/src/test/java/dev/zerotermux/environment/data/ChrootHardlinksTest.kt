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

/**
 * The chroot first-start hardlink restore: a link2symlink group on disk becomes real hard
 * links once the generated script runs — every name shares one inode with the right link
 * count and no `.l2s.` machinery is left. The script is what su executes on device, so the
 * test runs it with sh on the host, where link(2) is permitted.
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

    private fun runScript(rootfs: File): ChrootHardlinks.Plan {
        val plan = ChrootHardlinks.plan(rootfs)
        val script = File(temporaryFolder.root, "restore-${System.nanoTime()}.sh")
        script.writeText(plan.script)
        val process = ProcessBuilder("sh", script.absolutePath).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        assertEquals("restore script failed: $output", 0, process.waitFor())
        return plan
    }

    private fun nlink(path: File): Int =
        (Files.getAttribute(path.toPath(), "unix:nlink") as Number).toInt()

    @Test
    fun link2SymlinkGroupBecomesRealHardlinks() {
        assumePosix()
        val rootfs = temporaryFolder.newFolder("rootfs")
        // perl + perl5.40.1 style group: two names, one backing file.
        writeGroup(rootfs, "usr/bin", "perl", listOf("perl", "perl5.40.1"), "perl-binary")

        val plan = runScript(rootfs)
        assertTrue(plan.skipped.isEmpty())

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

        val plan = runScript(rootfs)
        assertTrue(plan.skipped.isEmpty())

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
    fun countMismatchLeavesTheGroupUntouched() {
        assumePosix()
        val rootfs = temporaryFolder.newFolder("rootfs")
        // The backing claims 3 names but only 2 member links exist: member discovery
        // cannot be trusted, so nothing may be touched.
        writeGroup(rootfs, "bin", "tool", listOf("tool", "tool2"), "elf")
        // Rewrite the backing name to claim three names and point the indirection at it.
        val canonical = rootfs.canonicalFile.toPath().toString()
        val oldBacking = File(rootfs, "bin/.l2s.tool0001.0002")
        val newBacking = File(rootfs, "bin/.l2s.tool0001.0003")
        assertTrue(oldBacking.renameTo(newBacking))
        Files.delete(File(rootfs, "bin/.l2s.tool0001").toPath())
        Files.createSymbolicLink(
            File(rootfs, "bin/.l2s.tool0001").toPath(),
            File("$canonical/bin/.l2s.tool0001.0003").toPath(),
        )

        val plan = ChrootHardlinks.plan(rootfs)
        assertEquals(listOf("bin/.l2s.tool0001"), plan.skipped)
        // The group must survive untouched: members still resolve through the indirection.
        assertEquals("elf", File(rootfs, "bin/tool").readText())
        assertEquals("elf", File(rootfs, "bin/tool2").readText())
        assertTrue(Files.isSymbolicLink(File(rootfs, "bin/tool").toPath()))
        assertTrue(newBacking.isFile)
    }

    @Test
    fun leftoverMachineryIsRemovedButLiveGroupsAreKept() {
        assumePosix()
        val rootfs = temporaryFolder.newFolder("rootfs")
        writeGroup(rootfs, "bin", "tool", listOf("tool", "tool2"), "elf")
        // Orphans a killed restore could leave: a backing file with no indirection, and
        // a dangling indirection with no members.
        File(rootfs, "bin/.l2s.orphan0001.0002").apply {
            parentFile.mkdirs()
            writeText("orphan")
        }
        link(
            File(rootfs, "bin/.l2s.dead0001"),
            rootfs.canonicalFile.toPath().resolve("bin/.l2s.dead0001.0002").toString(),
        )

        val plan = runScript(rootfs)
        assertTrue(plan.skipped.isEmpty())

        assertEquals("elf", File(rootfs, "bin/tool").readText())
        assertTrue(Files.isSameFile(File(rootfs, "bin/tool").toPath(), File(rootfs, "bin/tool2").toPath()))
        listOf(".l2s.tool0001", ".l2s.tool0001.0002", ".l2s.orphan0001.0002", ".l2s.dead0001")
            .forEach { name ->
                assertFalse("$name should be gone", File(rootfs, "bin/$name").exists())
            }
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

        val plan = ChrootHardlinks.plan(rootfs)
        assertTrue(plan.script.isEmpty())
        assertTrue(plan.skipped.isEmpty())
        assertTrue(Files.isSymbolicLink(File(rootfs, "bin/sh").toPath()))
        assertEquals("busybox", Files.readSymbolicLink(File(rootfs, "bin/sh").toPath()).toString())
    }
}
