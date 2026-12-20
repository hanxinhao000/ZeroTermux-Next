package dev.zerotermux.files

import dev.zerotermux.runtime.ZtRootError
import dev.zerotermux.runtime.ZtRootHost
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions

/**
 * The file manager subcommands (ls, stat, resolve, read, write, mkdir, rename, symlink) of the
 * host build of libztroot.so, run against a throw-away rootfs: the checks that used to be
 * shell text in SuFileSystemTest now run the real program.
 */
class ZtRootFilesTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private lateinit var root: File
    private lateinit var mounts: Map<String, String>

    @Before
    fun setUp() {
        ZtRootHost.program()
        root = temporaryFolder.newFolder("rootfs").canonicalFile
        File(root, "etc").mkdirs()
        File(root, "usr/lib").mkdirs()
        mounts = mapOf(
            "ZTROOT_MOUNTS_FILE" to temporaryFolder.newFile("mounts").also { it.writeText("tmpfs /proc proc rw 0 0\n") }.path,
        )
    }

    /** Creating files inside a rootfs gives them root's owner, which only root may do. */
    private fun assumeRoot() = assumeTrue("needs root to chown", System.getProperty("user.name") == "root")

    private fun run(vararg args: String, stdin: ByteArray = ByteArray(0)) =
        ZtRootHost.run(args.toList(), stdin = stdin, environment = mounts)

    private fun inRoot(vararg args: String, stdin: ByteArray = ByteArray(0)) =
        run(*(listOf(args[0], "--root", root.path) + args.drop(1)).toTypedArray(), stdin = stdin)

    private fun error(result: ZtRootHost.Result): ZtRootError {
        assertEquals(1, result.exitCode)
        return assertNotNull(ZtRootError.parse(result.stderr))
    }

    private fun link(name: String, target: String) =
        Files.createSymbolicLink(File(root, name).toPath(), File(target).toPath())

    private fun tokens(bytes: ByteArray): List<String> {
        val out = mutableListOf<String>()
        var start = 0
        for (i in bytes.indices) {
            if (bytes[i] == 0.toByte()) {
                out += String(bytes, start, i - start, Charsets.UTF_8)
                start = i + 1
            }
        }
        return out
    }

    /** The write input format: <4 byte big-endian length><bytes> chunks, then a zero length. */
    private fun frames(vararg chunks: ByteArray, end: Boolean = true): ByteArray {
        val out = ByteArrayOutputStream()
        for (chunk in chunks) {
            out.write(byteArrayOf((chunk.size ushr 24).toByte(), (chunk.size ushr 16).toByte(), (chunk.size ushr 8).toByte(), chunk.size.toByte()))
            out.write(chunk)
        }
        if (end) out.write(ByteArray(4))
        return out.toByteArray()
    }

    // region ls and stat

    @Test
    fun listsEntriesSortedWithMetaAndTheMountTableFirst() {
        File(root, "b.txt").writeText("12345")
        File(root, "a dir").mkdirs()
        File(root, "line1\nline2").writeText("")
        File(root, "日本語").writeText("x")
        val result = inRoot("ls", "/")
        assertEquals(0, result.exitCode)
        val tokens = tokens(result.stdout)
        assertEquals("tmpfs /proc proc rw 0 0\n", tokens[0])
        val names = tokens.drop(1).chunked(2).map { it[1] }
        assertEquals(listOf("a dir", "b.txt", "etc", "line1\nline2", "usr", "日本語"), names)
        val meta = tokens.drop(1).chunked(2).first { it[1] == "b.txt" }[0].split('|')
        assertEquals(0x8000, meta[0].toInt(16) and 0xf000)
        assertEquals("5", meta[1])
    }

    @Test
    fun anEmptyDirectoryListsOnlyTheMountTable() {
        val result = inRoot("ls", "/etc")
        assertEquals(0, result.exitCode)
        assertEquals(1, tokens(result.stdout).size)
    }

    @Test
    fun listsSymlinkTargetsExactlyAndMarksDirectoryLinks() {
        link("abs-dir", "/usr/lib")
        link("rel-file", "etc/hosts")
        File(root, "etc/hosts").writeText("h")
        link("dangling", "/nonexistent")
        link("newline-target", "a\nb")
        link("loop-a", "loop-b")
        link("loop-b", "loop-a")
        val tokens = tokens(inRoot("ls", "/").stdout).drop(1)
        val byName = HashMap<String, List<String>>()
        var i = 0
        while (i < tokens.size) {
            val meta = tokens[i].split('|')[0].toInt(16)
            val name = tokens[i + 1]
            if (meta and 0xf000 == 0xa000) {
                byName[name] = listOf(tokens[i + 2], tokens[i + 3])
                i += 4
            } else {
                i += 2
            }
        }
        assertEquals(listOf("/usr/lib", "1"), byName["abs-dir"])
        assertEquals(listOf("etc/hosts", "0"), byName["rel-file"])
        assertEquals(listOf("/nonexistent", "0"), byName["dangling"])
        assertEquals(listOf("a\nb", "0"), byName["newline-target"])
        assertEquals(listOf("loop-b", "0"), byName["loop-a"])
    }

    @Test
    fun anAbsoluteLinkIsFollowedInsideTheRootfsNotTheHost() {
        // /usr/lib exists on the host; here it must be the rootfs's own, which holds one file.
        File(root, "usr/lib/inside").writeText("")
        link("lib", "/usr/lib")
        val names = tokens(inRoot("ls", "/lib").stdout).drop(1).chunked(2).map { it[1] }
        assertEquals(listOf("inside"), names)
    }

    @Test
    fun dotDotNeverLeavesTheRootfs() {
        File(temporaryFolder.root, "outside.txt").writeText("secret")
        link("escape", "../../../../outside.txt")
        File(root, "outside.txt").writeText("inside")
        assertEquals("inside", inRoot("read", "/escape").text)
        assertEquals("inside", inRoot("read", "/../../../outside.txt").text)
    }

    @Test
    fun listingAMissingOrNonDirectoryFailsWithItsErrno() {
        File(root, "file").writeText("x")
        assertEquals("ENOENT", error(inRoot("ls", "/nope")).errno)
        assertEquals("ENOTDIR", error(inRoot("ls", "/file")).errno)
        assertEquals("ENOTDIR", error(inRoot("ls", "/file/inner")).errno)
        link("l1", "l2")
        link("l2", "l1")
        assertEquals("ELOOP", error(inRoot("ls", "/l1")).errno)
    }

    @Test
    fun statDescribesTheEntryItselfAndMissingPathsAreEmpty() {
        File(root, "f").writeText("abc")
        link("l", "f")
        val file = tokens(inRoot("stat", "/f").stdout)
        assertEquals(2, file.size)
        assertTrue(file[1].startsWith("81"))
        val symlink = tokens(inRoot("stat", "/l").stdout)
        assertEquals(listOf("f", "0"), symlink.drop(2))
        assertEquals(1, tokens(inRoot("stat", "/missing").stdout).size)
        assertEquals(1, tokens(inRoot("stat", "/missing/deeper").stdout).size)
        assertEquals(1, tokens(inRoot("stat", "/f/deeper").stdout).size)
        val top = tokens(inRoot("stat", "/").stdout)
        assertEquals(0x4000, top[1].split('|')[0].toInt(16) and 0xf000)
    }

    @Test
    fun withoutARootTheDeviceItselfIsListed() {
        File(root, "plain").writeText("")
        val result = run("ls", root.path)
        assertEquals(listOf("etc", "plain", "usr"), tokens(result.stdout).drop(1).chunked(2).map { it[1] })
    }

    // endregion

    // region resolve

    @Test
    fun resolvePrintsTheDevicePathAndKeepsTheFinalLink() {
        link("lib", "/usr/lib")
        link("last", "/etc")
        assertEquals("${root.path}/usr/lib/x\u0000", inRoot("resolve", "/lib/x").text)
        assertEquals("${root.path}/last\u0000", inRoot("resolve", "/last").text)
        assertEquals("${root.path}/etc\u0000", inRoot("resolve", "--follow", "/last").text)
        assertEquals("${root.path}\u0000", inRoot("resolve", "/").text)
        assertEquals("${root.path}\u0000", inRoot("resolve", "/../..").text)
    }

    @Test
    fun resolveWithExistRequiresTheFinalComponent() {
        File(root, "there").writeText("")
        assertEquals(0, inRoot("resolve", "--exist", "/there").exitCode)
        assertEquals("ENOENT", error(inRoot("resolve", "--exist", "/missing")).errno)
        link("dangling", "/nowhere")
        assertEquals(0, inRoot("resolve", "--exist", "/dangling").exitCode)
    }

    // endregion

    // region read

    @Test
    fun readCopiesBytesExactly() {
        val bytes = ByteArray(300_000) { (it * 31).toByte() }
        File(root, "bin").writeBytes(bytes)
        link("via-link", "/bin")
        assertArrayEquals(bytes, inRoot("read", "/via-link").stdout)
    }

    @Test
    fun readFailsOnDirectoriesAndMissingFiles() {
        assertEquals("EISDIR", error(inRoot("read", "/etc")).errno)
        assertEquals("ENOENT", error(inRoot("read", "/missing")).errno)
        assertEquals("ENOENT", error(inRoot("read", "/missing/x")).errno)
    }

    // endregion

    // region write

    @Test
    fun writeFromStdinCommitsAfterTheFinalChunk() {
        assumeRoot()
        val result = inRoot("write", "/etc/new", stdin = frames("hel".toByteArray(), "lo".toByteArray()))
        assertEquals(0, result.exitCode)
        assertEquals("READY\n", result.text)
        assertEquals("hello", File(root, "etc/new").readText())
        assertEquals(listOf("new"), File(root, "etc").list()!!.toList())
    }

    @Test
    fun anInterruptedUploadLeavesTheOldFileAndNoTemporary() {
        File(root, "etc/f").writeText("old")
        val result = inRoot("write", "/etc/f", stdin = frames("partial".toByteArray(), end = false))
        assertEquals("EIO", error(result).errno)
        assertEquals("old", File(root, "etc/f").readText())
        assertEquals(listOf("f"), File(root, "etc").list()!!.toList())
        val cut = frames("x".toByteArray()).copyOf(6)
        assertEquals("EIO", error(inRoot("write", "/etc/g", stdin = cut)).errno)
        assertFalse(File(root, "etc/g").exists())
    }

    @Test
    fun writeReplacesALinkInsteadOfFollowingIt() {
        assumeRoot()
        File(root, "target").writeText("keep")
        link("etc/l", "/target")
        assertEquals(0, inRoot("write", "/etc/l", stdin = frames("new".toByteArray())).exitCode)
        assertEquals("keep", File(root, "target").readText())
        assertFalse(Files.isSymbolicLink(File(root, "etc/l").toPath()))
        assertEquals("new", File(root, "etc/l").readText())
    }

    @Test
    fun writeFollowsParentLinksInsideTheRootfs() {
        assumeRoot()
        link("conf", "/etc")
        assertEquals(0, inRoot("write", "/conf/x", stdin = frames("v".toByteArray())).exitCode)
        assertEquals("v", File(root, "etc/x").readText())
    }

    @Test
    fun writeErrors() {
        assertEquals("EISDIR", error(inRoot("write", "/etc", stdin = frames())).errno)
        assertEquals("EISDIR", error(inRoot("write", "/", stdin = frames())).errno)
        assertEquals("ENOENT", error(inRoot("write", "/missing/x", stdin = frames())).errno)
        assertEquals("ENOENT", error(inRoot("write", "--from", File(root, "no-source").path, "/etc/x")).errno)
        assertFalse(File(root, "etc").list()!!.any { it.startsWith(".zt-tmp") })
    }

    @Test
    fun likeCopiesModeFromTheReference() {
        val target = File(root, "etc/passwd")
        target.writeText("old")
        Files.setPosixFilePermissions(target.toPath(), PosixFilePermissions.fromString("rw-r-----"))
        val staging = temporaryFolder.newFile("staged").also { it.writeText("new content") }
        val result = run("write", "--like", target.path, "--from", staging.path, target.path)
        assertEquals(0, result.exitCode)
        assertEquals("", result.text)
        assertEquals("new content", target.readText())
        assertEquals("rw-r-----", PosixFilePermissions.toString(Files.getPosixFilePermissions(target.toPath())))
        assertTrue(staging.exists())
    }

    @Test
    fun likeWithAMissingReferenceFails() {
        val staging = temporaryFolder.newFile("staged2")
        val result = run("write", "--like", File(root, "none").path, "--from", staging.path, File(root, "out").path)
        assertEquals("ENOENT", error(result).errno)
        assertFalse(File(root, "out").exists())
    }

    @Test
    fun executableFlagSetsTheOwnerExecuteBit() {
        assertEquals(0, run("write", "--exec", File(root, "run.sh").path, stdin = frames("#!/bin/sh".toByteArray())).exitCode)
        assertEquals("rwxr--r--", PosixFilePermissions.toString(Files.getPosixFilePermissions(File(root, "run.sh").toPath())))
        assertEquals(0, run("write", File(root, "plain").path, stdin = frames("x".toByteArray())).exitCode)
        assertEquals("rw-r--r--", PosixFilePermissions.toString(Files.getPosixFilePermissions(File(root, "plain").toPath())))
    }

    @Test
    fun largeUploadsKeepEveryByte() {
        assumeRoot()
        val bytes = ByteArray(1_000_000) { (it % 251).toByte() }
        val chunks = bytes.toList().chunked(70_000).map { it.toByteArray() }
        assertEquals(0, inRoot("write", "/big", stdin = frames(*chunks.toTypedArray())).exitCode)
        assertArrayEquals(bytes, File(root, "big").readBytes())
    }

    // endregion

    // region mkdir, symlink, rename

    @Test
    fun mkdirCreatesAndReportsExistingAndMissingParents() {
        assertEquals(0, inRoot("mkdir", "/etc/new dir").exitCode)
        assertTrue(File(root, "etc/new dir").isDirectory)
        assertEquals("EEXIST", error(inRoot("mkdir", "/etc")).errno)
        assertEquals("EEXIST", error(inRoot("mkdir", "/")).errno)
        assertEquals("ENOENT", error(inRoot("mkdir", "/no/parent")).errno)
        link("dangling", "/nowhere")
        assertEquals("EEXIST", error(inRoot("mkdir", "/dangling")).errno)
    }

    @Test
    fun symlinkStoresTheTargetExactly() {
        assertEquals(0, inRoot("symlink", "../a\nb target", "/etc/l").exitCode)
        assertEquals("../a\nb target", Files.readSymbolicLink(File(root, "etc/l").toPath()).toString())
        assertEquals("EEXIST", error(inRoot("symlink", "x", "/etc/l")).errno)
        assertEquals("ENOENT", error(inRoot("symlink", "x", "/missing/l")).errno)
        assertEquals("EEXIST", error(inRoot("symlink", "x", "/")).errno)
    }

    @Test
    fun renameMovesFilesDirectoriesAndLinks() {
        File(root, "etc/a").writeText("a")
        assertEquals(0, inRoot("rename", "/etc/a", "/etc/b").exitCode)
        assertEquals("a", File(root, "etc/b").readText())
        File(root, "d/sub").mkdirs()
        assertEquals(0, inRoot("rename", "/d", "/etc/d2").exitCode)
        assertTrue(File(root, "etc/d2/sub").isDirectory)
        link("lnk", "/etc/b")
        assertEquals(0, inRoot("rename", "/lnk", "/lnk2").exitCode)
        assertEquals("/etc/b", Files.readSymbolicLink(File(root, "lnk2").toPath()).toString())
        assertEquals("a", File(root, "etc/b").readText())
    }

    @Test
    fun renameErrors() {
        File(root, "etc/a").writeText("a")
        File(root, "etc/b").writeText("b")
        assertEquals("EEXIST", error(inRoot("rename", "/etc/a", "/etc/b")).errno)
        assertEquals("ENOENT", error(inRoot("rename", "/etc/none", "/etc/c")).errno)
        assertEquals("ENOENT", error(inRoot("rename", "/etc/a", "/missing/c")).errno)
        assertEquals("b", File(root, "etc/b").readText())
        assertEquals("a", File(root, "etc/a").readText())
    }

    @Test
    fun renameWithTheGuardRefusesASourceWithMountsUnderIt() {
        File(root, "env/rootfs/proc").mkdirs()
        val table = temporaryFolder.newFile("mounts2")
        table.writeText("proc ${root.path}/env/rootfs/proc proc rw 0 0\n")
        val blocked = ZtRootHost.run(
            listOf("rename", "--root", root.path, "--guard-source", "/env", "/env2"),
            environment = mapOf("ZTROOT_MOUNTS_FILE" to table.path),
        )
        assertTrue(error(blocked).mountsRemain)
        assertTrue(File(root, "env").exists())
        assertFalse(File(root, "env2").exists())
        table.writeText("")
        val allowed = ZtRootHost.run(
            listOf("rename", "--root", root.path, "--guard-source", "/env", "/env2"),
            environment = mapOf("ZTROOT_MOUNTS_FILE" to table.path),
        )
        assertEquals(0, allowed.exitCode)
        assertTrue(File(root, "env2").exists())
    }

    // endregion

    @Test
    fun usageErrorsExitWithTwoAndNoErrorLine() {
        for (command in listOf("ls", "stat", "resolve", "read", "write", "mkdir", "rename", "symlink")) {
            val result = run(command)
            assertEquals(command, 2, result.exitCode)
            assertEquals(command, null, ZtRootError.parse(result.stderr))
        }
        assertEquals(2, run("ls", "--root").exitCode)
    }
}

