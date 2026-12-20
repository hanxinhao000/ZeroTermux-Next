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
    fun `plan restores link2symlink groups to hard link operations`() {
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

        val operations = ChrootHardlinks.plan(rootfs)
        val script = operations.joinToString("\n")
        assertTrue(operations.any { it is ChrootHardlinks.Operation.Link })
        assertTrue(script.contains("member-a"))
        assertTrue(script.contains("member-b"))
        assertTrue(script.contains(".l2s.data0001.0002"))
    }

    @Test
    fun `plan restores re-encoded groups whose indirection name ends in digits`() {
        // A backup round-trip re-encodes an .l2s group whose data file already lived
        // under .l2s/: the new indirection's name then ends ".<digits>.<digits>" and
        // matches the backing pattern, so members were misread as orphan indirections
        // and the whole group deleted instead of restored (emulator-5560, env 13).
        val rootfs = folder.newFolder("rootfs-reenc")
        val l2s = File(rootfs, ".l2s").apply { mkdirs() }
        val rootDir = File(rootfs, "root").apply { mkdirs() }
        val backingName = ".l2s..l2s..l2s.hl-a0001.00020001.00030001.0004"
        val indirectionName = ".l2s..l2s..l2s.hl-a0001.00020001.00030001"
        File(l2s, backingName).writeText("zt-hl-test\n")
        val canonicalL2s = l2s.canonicalFile.toPath()
        val indirection = File(l2s, indirectionName)
        Files.createSymbolicLink(indirection.toPath(), canonicalL2s.resolve(backingName))
        listOf(
            File(l2s, ".l2s..l2s.hl-a0001.00020001.0003"),
            File(l2s, ".l2s.hl-a0001.0002"),
            File(rootDir, "hl-a"),
            File(rootDir, "hl-b"),
        ).forEach { member ->
            Files.createSymbolicLink(member.toPath(), canonicalL2s.resolve(indirectionName))
        }
        // The literal symlinks the package carried stay relative and are not machinery.
        Files.createSymbolicLink(
            File(l2s, ".l2s.hl-a0001").toPath(),
            java.nio.file.Paths.get(".l2s.hl-a0001.0002"),
        )
        Files.createSymbolicLink(
            File(l2s, ".l2s..l2s.hl-a0001.00020001").toPath(),
            java.nio.file.Paths.get(".l2s..l2s.hl-a0001.00020001.0003"),
        )

        val operations = ChrootHardlinks.plan(rootfs)
        val script = operations.joinToString("\n")
        assertTrue(operations.any { it is ChrootHardlinks.Operation.Link })
        assertTrue(script.contains("hl-a"))
        assertTrue(script.contains("hl-b"))
        assertTrue(script.contains(".l2s.hl-a0001.0002"))
        assertTrue(script.contains(".l2s..l2s.hl-a0001.00020001.0003"))
    }
}
