package dev.zerotermux.environment.data

import dev.zerotermux.runtime.ZtRootHost
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * `ztroot apply-manifest` run for real on the host, fed by [ChrootOwnership.manifestList]
 * like the app does. A process may give files to its own user and group, so the owner
 * checks use the test's own ids unless the run is root.
 */
class ZtRootApplyManifestTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val self: Pair<Int, Int>
        get() {
            val probe = temporaryFolder.newFile()
            return ZtRootFixtures.uid(probe.toPath()) to ZtRootFixtures.gid(probe.toPath())
        }

    private fun apply(root: File, entries: List<ChrootOwnership.Entry>): dev.zerotermux.runtime.ZtRootHost.Result {
        val list = temporaryFolder.newFile()
        list.writeBytes(ChrootOwnership.manifestList(entries))
        return ZtRootHost.run(listOf("apply-manifest", root.path, list.path))
    }

    private fun applyRaw(root: File, bytes: ByteArray): dev.zerotermux.runtime.ZtRootHost.Result {
        val list = temporaryFolder.newFile()
        list.writeBytes(bytes)
        return ZtRootHost.run(listOf("apply-manifest", root.path, list.path))
    }

    private fun rootfs(): File = temporaryFolder.newFolder("rootfs").apply {
        File(this, "usr/bin").mkdirs()
        File(this, "usr/bin/sudo").writeText("x")
        File(this, "var/mail").mkdirs()
    }

    @Test
    fun appliesSpecialModeBitsToFilesAndDirectories() {
        val root = rootfs()
        val result = apply(
            root,
            listOf(
                ChrootOwnership.Entry("usr/bin/sudo", 0, 0, 0b100_111_101_101),
                ChrootOwnership.Entry("var/mail", 0, 0, 0b010_111_111_101),
            ),
        )
        assertEquals(result.stderr, 0, result.exitCode)
        assertEquals("APPLIED 0 2 0\n", result.text)
        assertEquals(0b100_111_101_101, ZtRootFixtures.permissions(File(root, "usr/bin/sudo").toPath()))
        assertEquals(0b010_111_111_101, ZtRootFixtures.permissions(File(root, "var/mail").toPath()))
    }

    @Test
    fun entriesThatAreRootOwnedWithoutSpecialBitsChangeNothing() {
        val root = rootfs()
        val before = ZtRootFixtures.permissions(File(root, "usr/bin/sudo").toPath())
        val result = apply(root, listOf(ChrootOwnership.Entry("usr/bin/sudo", 0, 0, 0b111_101_101)))
        assertEquals("APPLIED 0 0 0\n", result.text)
        assertEquals(before, ZtRootFixtures.permissions(File(root, "usr/bin/sudo").toPath()))
    }

    @Test
    fun chownsToTheRecordedOwnerBeforeChmodding() {
        val (uid, gid) = self
        // A non-root run can only give files to itself, and itself must not be 0 for the
        // entry to count as non-default; a root run uses made-up ids.
        val (wantUid, wantGid) = if (ZtRootFixtures.isRoot) 1234 to 5678 else uid to gid
        assumeTrue(wantUid != 0 || wantGid != 0)
        val root = rootfs()
        val result = apply(root, listOf(ChrootOwnership.Entry("usr/bin/sudo", wantUid, wantGid, 0b100_111_101_101)))
        assertEquals(result.stderr, 0, result.exitCode)
        assertEquals("APPLIED 1 1 0\n", result.text)
        val sudo = File(root, "usr/bin/sudo").toPath()
        assertEquals(wantUid, ZtRootFixtures.uid(sudo))
        assertEquals(wantGid, ZtRootFixtures.gid(sudo))
        // chown clears setuid, so the bit being there proves chmod ran after it.
        assertEquals(0b100_111_101_101, ZtRootFixtures.permissions(sudo))
    }

    @Test
    fun skipsAnEntryBelowASymlinkedDirectoryAndNeverTouchesTheOutside() {
        val outside = temporaryFolder.newFolder("outside")
        val victim = File(outside, "victim").apply { writeText("v") }
        val before = ZtRootFixtures.permissions(victim.toPath())
        val root = rootfs()
        ZtRootFixtures.symlink(File(root, "escape"), outside.path)
        val result = apply(root, listOf(ChrootOwnership.Entry("escape/victim", 0, 0, 0b100_111_101_101)))
        assertEquals(result.stderr, 0, result.exitCode)
        assertTrue(result.text, result.text.contains("SKIP ancestor escape/victim\n"))
        assertTrue(result.text.endsWith("APPLIED 0 0 1\n"))
        assertEquals(before, ZtRootFixtures.permissions(victim.toPath()))
    }

    @Test
    fun anEntryThatIsAnAbsoluteSymlinkItselfKeepsItsTargetUntouched() {
        val outside = temporaryFolder.newFile("outside-file")
        val before = ZtRootFixtures.permissions(outside.toPath())
        val root = rootfs()
        ZtRootFixtures.symlink(File(root, "etc/mtab"), outside.path)
        val result = apply(root, listOf(ChrootOwnership.Entry("etc/mtab", 0, 0, 0b100_111_101_101)))
        assertEquals(result.stderr, 0, result.exitCode)
        assertEquals("a link only takes the owner", "APPLIED 0 0 0\n", result.text)
        assertEquals(before, ZtRootFixtures.permissions(outside.toPath()))
    }

    @Test
    fun skipsMissingAndMalformedPathsByName() {
        val root = rootfs()
        val entries = listOf(
            ChrootOwnership.Entry("usr/bin/gone", 0, 0, 0b100_111_101_101),
            ChrootOwnership.Entry("nope/deep/er", 0, 0, 0b100_111_101_101),
            ChrootOwnership.Entry("../outside", 0, 0, 0b100_111_101_101),
            ChrootOwnership.Entry("/etc/passwd", 0, 0, 0b100_111_101_101),
            ChrootOwnership.Entry("usr//bin", 0, 0, 0b100_111_101_101),
            ChrootOwnership.Entry("./usr", 0, 0, 0b100_111_101_101),
            ChrootOwnership.Entry("", 0, 0, 0b100_111_101_101),
            ChrootOwnership.Entry("usr/", 0, 0, 0b100_111_101_101),
        )
        val result = apply(root, entries)
        assertEquals(result.stderr, 0, result.exitCode)
        val lines = result.text.lines()
        assertTrue(lines.contains("SKIP missing usr/bin/gone"))
        assertTrue(lines.contains("SKIP missing nope/deep/er"))
        assertTrue(lines.contains("SKIP bad-path ../outside"))
        assertTrue(lines.contains("SKIP bad-path /etc/passwd"))
        assertTrue(lines.contains("SKIP bad-path usr//bin"))
        assertTrue(lines.contains("SKIP bad-path ./usr"))
        assertTrue(lines.contains("SKIP bad-path "))
        assertTrue(lines.contains("SKIP bad-path usr/"))
        assertTrue(lines.contains("APPLIED 0 0 8"))
    }

    @Test
    fun unusualNamesSurviveTheList() {
        val root = temporaryFolder.newFolder("rootfs")
        val names = listOf("with space", "new\nline", "файл-文件-🙂", "-dash")
        names.forEach { File(root, it).writeText("x") }
        val result = apply(root, names.map { ChrootOwnership.Entry(it, 0, 0, 0b010_111_101_101) })
        assertEquals(result.stderr, 0, result.exitCode)
        assertEquals("APPLIED 0 4 0\n", result.text)
        names.forEach { assertEquals(it, 0b010_111_101_101, ZtRootFixtures.permissions(File(root, it).toPath())) }
    }

    @Test
    fun anEmptyListAppliesNothing() {
        val result = applyRaw(rootfs(), ByteArray(0))
        assertEquals("APPLIED 0 0 0\n", result.text)
    }

    @Test
    fun aDamagedListFailsInsteadOfApplyingPartOfIt() {
        val root = rootfs()
        val before = ZtRootFixtures.permissions(File(root, "usr/bin/sudo").toPath())
        val truncated = ZtRootFixtures.nulList("0", "0", "2541", "usr/bin/sudo", "0", "0", "2541")
        val result = applyRaw(root, truncated)
        assertEquals(1, result.exitCode)
        assertEquals("parse-list", ZtRootFixtures.error(result.stderr).step)
        assertEquals("EINVAL", ZtRootFixtures.error(result.stderr).errno)
        assertEquals("nothing was applied", before, ZtRootFixtures.permissions(File(root, "usr/bin/sudo").toPath()))
        for (bad in listOf(
            ZtRootFixtures.nulList("x", "0", "1", "a"),
            ZtRootFixtures.nulList("0", "0", "8192", "a"),
            ZtRootFixtures.nulList("0", "0", "", "a"),
            ZtRootFixtures.nulList("-1", "0", "1", "a"),
            ZtRootFixtures.nulList("4294967295", "0", "1", "a"),
        )) {
            val outcome = applyRaw(root, bad)
            assertEquals(1, outcome.exitCode)
            assertEquals("EINVAL", ZtRootFixtures.error(outcome.stderr).errno)
        }
    }

    @Test
    fun missingInputsAreReportedWithTheirPath() {
        val root = rootfs()
        val noList = ZtRootHost.run(listOf("apply-manifest", root.path, File(temporaryFolder.root, "none").path))
        assertEquals("open-list", ZtRootFixtures.error(noList.stderr).step)
        assertEquals("ENOENT", ZtRootFixtures.error(noList.stderr).errno)
        val list = temporaryFolder.newFile()
        val noRoot = ZtRootHost.run(listOf("apply-manifest", File(temporaryFolder.root, "none").path, list.path))
        assertEquals("open-root", ZtRootFixtures.error(noRoot.stderr).step)
        assertEquals(2, ZtRootHost.run(listOf("apply-manifest")).exitCode)
        assertEquals(2, ZtRootHost.run(listOf("apply-manifest", "relative", list.path)).exitCode)
    }

    @Test
    fun reportsProgressOverBothPasses() {
        val root = rootfs()
        val result = apply(root, listOf(ChrootOwnership.Entry("usr/bin/sudo", 0, 0, 0b100_111_101_101)))
        assertTrue(result.stderr, result.stderr.contains("PROGRESS 2 2"))
    }

    @Test
    fun aPlantedSymlinkAtTheEntryIsNotChmoddedThroughItsDirectoryAncestors() {
        val root = rootfs()
        val outsideDir = temporaryFolder.newFolder("elsewhere")
        File(outsideDir, "sudo").writeText("x")
        val before = ZtRootFixtures.permissions(File(outsideDir, "sudo").toPath())
        // The guest replaced usr/bin with a link to a directory outside the rootfs.
        File(root, "usr/bin/sudo").delete()
        File(root, "usr/bin").delete()
        Files.createSymbolicLink(File(root, "usr/bin").toPath(), outsideDir.toPath())
        val result = apply(root, listOf(ChrootOwnership.Entry("usr/bin/sudo", 0, 0, 0b100_111_101_101)))
        assertEquals(result.stderr, 0, result.exitCode)
        assertTrue(result.text.contains("SKIP ancestor usr/bin/sudo"))
        assertEquals(before, ZtRootFixtures.permissions(File(outsideDir, "sudo").toPath()))
    }
}
