package dev.zerotermux.environment.data

import dev.zerotermux.runtime.ZtRootHost
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** `ztroot size` and `ztroot list-sockets` run for real on the host. */
class ZtRootSizeTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private fun size(base: File, vararg roots: String) = ZtRootHost.run(listOf("size", base.path) + roots)

    @Test
    fun countsAHeaderPerEntryAndTheContentsRoundedToBlocks() {
        val base = temporaryFolder.newFolder("base")
        File(base, "d").mkdirs()
        File(base, "d/small").writeText("x")
        File(base, "d/block").writeBytes(ByteArray(512))
        File(base, "d/over").writeBytes(ByteArray(513))
        File(base, "d/empty").writeText("")
        // d, small (512), block (512), over (1024), empty (0): five headers and 2048 content bytes.
        val result = size(base, "d")
        assertEquals(result.stderr, 0, result.exitCode)
        assertEquals("SIZE ${5 * 512 + 2048}\n", result.text)
    }

    @Test
    fun doesNotFollowLinksAndSumsSeveralRoots() {
        val base = temporaryFolder.newFolder("base")
        val outside = File(temporaryFolder.newFolder("outside"), "big").apply { writeBytes(ByteArray(100_000)) }
        ZtRootFixtures.symlink(File(base, "a"), outside.parentFile.path)
        File(base, "b").writeBytes(ByteArray(10))
        val result = size(base, "a", "b")
        assertEquals(result.stderr, 0, result.exitCode)
        // The link is one header; its target is not entered. The file is a header and a block.
        assertEquals("SIZE ${512 + 512 + 512}\n", result.text)
    }

    @Test
    fun aRootThatIsNotThereCountsForNothing() {
        val base = temporaryFolder.newFolder("base")
        assertEquals("SIZE 0\n", size(base, "missing").text)
        assertEquals("SIZE 0\n", size(base).text)
    }

    @Test
    fun aBaseThatIsNotThereFailsWithTheFixedLine() {
        val result = size(File(temporaryFolder.root, "missing"), "x")
        assertEquals(1, result.exitCode)
        assertEquals("ENOENT", ZtRootFixtures.error(result.stderr).errno)
    }

    @Test
    fun listsSocketsAsEscapedExcludePatterns() {
        val base = temporaryFolder.newFolder("base")
        File(base, "keep").mkdirs()
        ZtRootFixtures.socket(File(base, "keep"), "plain.sock")
        ZtRootFixtures.socket(File(base, "keep"), "a*b[1]?.sock")
        File(base, "keep/file").writeText("x")
        val output = File(temporaryFolder.root, "xcl")
        val result = ZtRootHost.run(listOf("list-sockets", output.path, base.path, "keep", "elsewhere"))
        assertEquals(result.stderr, 0, result.exitCode)
        assertEquals(
            listOf("keep/a\\*b\\[1\\]\\?.sock", "keep/plain.sock"),
            output.readLines().sorted(),
        )
        assertEquals(
            listOf("SOCKET keep/a*b[1]?.sock", "SOCKET keep/plain.sock"),
            result.text.lines().filter { it.isNotEmpty() }.sorted(),
        )
    }

    @Test
    fun withoutRootsOrSocketsTheExcludeFileIsEmpty() {
        val base = temporaryFolder.newFolder("base")
        File(base, "d").mkdirs()
        val output = File(temporaryFolder.root, "xcl")
        assertEquals(0, ZtRootHost.run(listOf("list-sockets", output.path, base.path)).exitCode)
        assertEquals(0L, output.length())
        assertEquals(0, ZtRootHost.run(listOf("list-sockets", output.path, base.path, "d")).exitCode)
        assertEquals(0L, output.length())
    }

    @Test
    fun anOutputThatCannotBeCreatedFails() {
        val base = temporaryFolder.newFolder("base")
        val result = ZtRootHost.run(listOf("list-sockets", File(temporaryFolder.root, "no/dir/xcl").path, base.path, "d"))
        assertEquals(1, result.exitCode)
        assertEquals("ENOENT", ZtRootFixtures.error(result.stderr).errno)
    }
}
