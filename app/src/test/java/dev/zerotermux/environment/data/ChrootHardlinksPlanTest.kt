package dev.zerotermux.environment.data

import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ChrootHardlinksPlanTest {

    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun `plan restores link2symlink groups to hard link shell lines`() {
        val rootfs = folder.newFolder("rootfs")
        val dir = File(rootfs, "zt-l2s").apply { mkdirs() }
        // The on-disk shape RootfsUnpack writes: a backing data file, an indirection
        // symlink to it and member symlinks to the indirection — all absolute host paths.
        val backing = File(dir, ".l2s.data0001.0002")
        backing.writeText("payload")
        // Link texts spell canonicalDir + name, the same spelling RootfsUnpack writes
        // (linkRoot.resolve(rel)): canonicalFile on the link itself would resolve it.
        val canonicalDir = dir.canonicalFile.toPath()
        val indirection = File(dir, ".l2s.data0001")
        Files.createSymbolicLink(indirection.toPath(), canonicalDir.resolve(".l2s.data0001.0002"))
        val memberA = File(dir, "member-a")
        Files.createSymbolicLink(memberA.toPath(), canonicalDir.resolve(".l2s.data0001"))
        val memberB = File(dir, "member-b")
        Files.createSymbolicLink(memberB.toPath(), canonicalDir.resolve(".l2s.data0001"))

        val script = ChrootHardlinks.plan(rootfs)
        println(script)
        assertTrue(script.contains("ln -f"))
        assertTrue(script.contains("member-a"))
        assertTrue(script.contains("member-b"))
        assertTrue(script.contains(".l2s.data0001.0002"))
    }
}
