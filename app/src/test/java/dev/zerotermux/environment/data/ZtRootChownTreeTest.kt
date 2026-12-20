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
 * `ztroot chown-tree` run for real on the host. A process may give files to its own user
 * and group, so most cases chown to the test's own ids; handing files to another id needs
 * root and is skipped without it.
 */
class ZtRootChownTreeTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val self: String
        get() {
            val probe = temporaryFolder.newFile()
            return "${ZtRootFixtures.uid(probe.toPath())}:${ZtRootFixtures.gid(probe.toPath())}"
        }

    private fun chown(vararg args: String, environment: Map<String, String> = emptyMap()) =
        ZtRootHost.run(listOf("chown-tree") + args, environment = environment)

    private fun perms(file: File) = ZtRootFixtures.permissions(file.toPath())

    private fun chmod(file: File, mode: Int) {
        Files.setPosixFilePermissions(file.toPath(), permissionSet(mode))
    }

    private fun permissionSet(mode: Int): Set<java.nio.file.attribute.PosixFilePermission> {
        val all = java.nio.file.attribute.PosixFilePermission.values()
        // The enum runs OWNER_READ .. OTHERS_EXECUTE, the high bit of the mode first.
        return all.filterIndexed { index, _ -> mode and (0b100_000_000 shr index) != 0 }.toSet()
    }

    @Test
    fun addsOwnerBitsToDirectoriesAndRegularFilesOnly() {
        val root = temporaryFolder.newFolder("rootfs")
        val dir = File(root, "d").apply { mkdirs() }
        val file = File(dir, "f").apply { writeText("x") }
        val readOnly = File(root, "ro").apply { writeText("y") }
        chmod(file, 0b100_000_000)
        chmod(readOnly, 0b100_100_100)
        chmod(dir, 0b101_101_101)
        val result = chown(root.path, "--to", self, "--add-dir-mode", "700", "--add-file-mode", "600")
        assertEquals(result.stderr, 0, result.exitCode)
        assertEquals(0b110_000_000, perms(file))
        assertEquals(0b110_100_100, perms(readOnly))
        assertEquals(0b111_101_101, perms(dir))
        assertTrue(result.text.startsWith("CHOWNED "))
    }

    @Test
    fun neverFollowsOrChmodsASymlinkAndLeavesItsTargetAlone() {
        val outside = temporaryFolder.newFile("outside")
        chmod(outside, 0b100_000_000)
        val root = temporaryFolder.newFolder("rootfs")
        ZtRootFixtures.symlink(File(root, "link"), outside.path)
        ZtRootFixtures.symlink(File(root, "dirlink"), temporaryFolder.root.path)
        val result = chown(root.path, "--to", self, "--add-dir-mode", "700", "--add-file-mode", "600")
        assertEquals(result.stderr, 0, result.exitCode)
        assertEquals("the target keeps its mode", 0b100_000_000, perms(outside))
    }

    @Test
    fun theTopModeIsSetFirstEvenOnAnUnreadableTop() {
        val root = temporaryFolder.newFolder("rootfs")
        File(root, "inner").writeText("x")
        chmod(root, 0b111_000_000)
        val result = chown(root.path, "--to", self, "--top-mode", "755")
        assertEquals(result.stderr, 0, result.exitCode)
        assertEquals(0b111_101_101, perms(root))
    }

    @Test
    fun skipsAnEntryByNameAtAnyDepthAndEverythingBelowIt() {
        val root = temporaryFolder.newFolder("rootfs")
        val skipped = File(root, "a/.rurienv").apply { parentFile.mkdirs(); mkdirs() }
        val below = File(skipped, "inside").apply { writeText("x") }
        val other = File(root, "a/other").apply { writeText("y") }
        // The directory is locked last: its mode would stop the chmod of what is inside.
        listOf(below, other).forEach { chmod(it, 0b100_000_000) }
        chmod(skipped, 0b101_000_000)
        val result = chown(root.path, "--to", self, "--skip", ".rurienv", "--add-dir-mode", "700", "--add-file-mode", "600")
        assertEquals(result.stderr, 0, result.exitCode)
        try {
            assertEquals(0b101_000_000, perms(skipped))
            assertEquals(0b100_000_000, perms(below))
            assertEquals(0b110_000_000, perms(other))
        } finally {
            chmod(skipped, 0b111_000_000)
        }
    }

    @Test
    fun withoutToItOnlyChangesModes() {
        val root = temporaryFolder.newFolder("rootfs")
        val file = File(root, "f").apply { writeText("x") }
        chmod(file, 0b100_000_000)
        val before = ZtRootFixtures.uid(file.toPath())
        assertEquals(0, chown(root.path, "--add-file-mode", "060").exitCode)
        assertEquals(before, ZtRootFixtures.uid(file.toPath()))
        assertEquals(0b100_110_000, perms(file))
    }

    @Test
    fun handlesUnusualNames() {
        val root = temporaryFolder.newFolder("rootfs")
        val names = listOf("a b", "new\nline", "файл-文件-🙂", "-x", "'quoted'", "x".repeat(255))
        names.forEach { File(root, it).writeText("x") }
        val result = chown(root.path, "--to", self, "--add-file-mode", "600")
        assertEquals(result.stderr, 0, result.exitCode)
        assertEquals("CHOWNED ${names.size + 1}\n", result.text)
    }

    @Test
    fun emptyDirectoryAndSingleFileRootsWork() {
        val empty = temporaryFolder.newFolder("empty")
        assertEquals("CHOWNED 1\n", chown(empty.path, "--to", self).text)
        val file = temporaryFolder.newFile("single")
        assertEquals("CHOWNED 1\n", chown(file.path, "--to", self).text)
    }

    @Test
    fun theGuardRefusesBeforeAnythingChanges() {
        val root = temporaryFolder.newFolder("rootfs")
        val file = File(root, "f").apply { writeText("x") }
        chmod(file, 0b100_000_000)
        val table = ZtRootFixtures.mountTable(temporaryFolder.root, "${root.canonicalPath}/sdcard")
        val result = ZtRootHost.run(
            listOf("chown-tree", "--guard", root.path, root.path, "--add-file-mode", "600"),
            environment = table,
        )
        assertEquals(1, result.exitCode)
        assertTrue(ZtRootFixtures.error(result.stderr).mountsRemain)
        assertEquals(0b100_000_000, perms(file))
    }

    @Test
    fun reportsEveryProblemAsTheFixedLine() {
        val missing = chown(File(temporaryFolder.root, "none").path, "--to", self)
        assertEquals(1, missing.exitCode)
        assertEquals("ENOENT", ZtRootFixtures.error(missing.stderr).errno)
        assertEquals("stat", ZtRootFixtures.error(missing.stderr).step)

        val refused = chown("/", "--to", self)
        assertEquals("EINVAL", ZtRootFixtures.error(refused.stderr).errno)

        val root = temporaryFolder.newFolder("rootfs").path
        for (bad in listOf(
            listOf("--to", "abc"), listOf("--to", "1"), listOf("--to", "1:"), listOf("--to", ":2"),
            listOf("--to", "1:2:3"), listOf("--top-mode", "999"), listOf("--add-dir-mode", "77777"),
            listOf("--add-file-mode", ""),
        )) {
            val result = chown(root, *bad.toTypedArray())
            assertEquals("$bad", 1, result.exitCode)
            assertEquals("$bad", "EINVAL", ZtRootFixtures.error(result.stderr).errno)
        }
    }

    @Test
    fun usageErrorsExitWithTwo() {
        assertEquals(2, chown().exitCode)
        assertEquals(2, chown("relative").exitCode)
        assertEquals(2, chown("/tmp", "--unknown").exitCode)
        assertEquals(2, chown("/tmp", "--to").exitCode)
    }

    @Test
    fun handsAWholeTreeToAnotherOwnerWhenRoot() {
        assumeTrue("giving files to another user needs root", ZtRootFixtures.isRoot)
        val root = temporaryFolder.newFolder("rootfs")
        File(root, "d").mkdirs()
        File(root, "d/f").writeText("x")
        ZtRootFixtures.symlink(File(root, "link"), "/etc/passwd")
        val result = chown(root.path, "--to", "10208:10209", "--add-dir-mode", "700", "--add-file-mode", "600")
        assertEquals(result.stderr, 0, result.exitCode)
        for (path in listOf("", "d", "d/f", "link")) {
            val p = File(root, path).toPath()
            assertEquals(10208, ZtRootFixtures.uid(p))
            assertEquals(10209, ZtRootFixtures.gid(p))
        }
        assertEquals("the link's target is not touched", 0, ZtRootFixtures.uid(File("/etc/passwd").toPath(), follow = true))
    }

    @Test
    fun aLostSetuidBitIsNotRestoredByTheAddedModes() {
        assumeTrue("chown only clears setuid when it changes the owner, which needs root", ZtRootFixtures.isRoot)
        val root = temporaryFolder.newFolder("rootfs")
        val file = File(root, "su").apply { writeText("x") }
        Files.setAttribute(file.toPath(), "unix:mode", 0b100_111_101_101)
        assertEquals(0, chown(root.path, "--to", "10208:10208", "--add-file-mode", "600").exitCode)
        assertEquals(0, ZtRootFixtures.permissions(file.toPath()) and 0b100_000_000_000)
    }

    private fun labels(log: File): List<Pair<String, String>> =
        if (!log.exists()) emptyList() else log.readLines().map { it.substringBefore('\t') to it.substringAfter('\t') }

    private fun labelEnvironment(log: File, label: String = "u:object_r:app_data_file:s0:c512,c768") =
        mapOf("ZTROOT_FAKE_CONTEXT" to label, "ZTROOT_CONTEXT_LOG" to log.path)

    @Test
    fun contextLikeGivesEveryEntryTheLabelWithoutChangingTheOwner() {
        val root = temporaryFolder.newFolder("rootfs")
        File(root, "d").mkdirs()
        File(root, "d/f").writeText("x")
        ZtRootFixtures.symlink(File(root, "link"), "/etc/passwd")
        val reference = temporaryFolder.newFolder("reference")
        val log = File(temporaryFolder.root, "labels.log")
        val before = ZtRootFixtures.uid(File(root, "d/f").toPath())
        val result = chown(root.path, "--context-like", reference.path, environment = labelEnvironment(log))
        assertEquals(result.stderr, 0, result.exitCode)
        val set = labels(log)
        assertEquals(
            listOf("", "d", "d/f", "link").map { File(root, it).path.trimEnd('/') }.sorted(),
            set.map { it.first }.sorted(),
        )
        assertTrue(set.all { it.second == "u:object_r:app_data_file:s0:c512,c768" })
        assertEquals(before, ZtRootFixtures.uid(File(root, "d/f").toPath()))
    }

    @Test
    fun likeGivesTheOwnerAndTheLabelOfTheReference() {
        val reference = temporaryFolder.newFolder("reference")
        val root = temporaryFolder.newFolder("rootfs")
        File(root, "f").writeText("x")
        val log = File(temporaryFolder.root, "labels.log")
        val result = chown(root.path, "--like", reference.path, environment = labelEnvironment(log))
        assertEquals(result.stderr, 0, result.exitCode)
        assertEquals(ZtRootFixtures.uid(reference.toPath()), ZtRootFixtures.uid(File(root, "f").toPath()))
        assertEquals(ZtRootFixtures.gid(reference.toPath()), ZtRootFixtures.gid(File(root, "f").toPath()))
        assertEquals(2, labels(log).size)
    }

    @Test
    fun aReferenceWithoutALabelLeavesTheLabelsAlone() {
        val reference = temporaryFolder.newFolder("reference")
        val root = temporaryFolder.newFolder("rootfs")
        File(root, "f").writeText("x")
        val log = File(temporaryFolder.root, "labels.log")
        // No fake label: the host has no SELinux, so the reference reads as unlabelled.
        val result = chown(root.path, "--context-like", reference.path, environment = mapOf("ZTROOT_CONTEXT_LOG" to log.path))
        assertEquals(result.stderr, 0, result.exitCode)
        assertEquals(emptyList<Pair<String, String>>(), labels(log))
    }

    @Test
    fun aReferenceThatIsMissingFails() {
        val root = temporaryFolder.newFolder("rootfs")
        val result = chown(root.path, "--like", File(temporaryFolder.root, "missing").path)
        assertEquals(1, result.exitCode)
        val error = ZtRootFixtures.error(result.stderr)
        assertEquals("stat-reference", error.step)
        assertEquals("ENOENT", error.errno)
        assertEquals(1, chown(root.path, "--context-like", File(temporaryFolder.root, "missing").path).exitCode)
    }
}
