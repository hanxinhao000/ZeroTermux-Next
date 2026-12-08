package dev.zerotermux.plugins

import dev.zerotermux.plugins.data.PluginIntegrity
import java.io.File
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.PosixFilePermission
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PluginIntegrityTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @After
    fun restorePermissions() {
        // Sealed trees have no write bits; give them back so the folder can be deleted.
        fun File.restore() {
            if (!FileSystems.getDefault().supportedFileAttributeViews().contains("posix")) {
                walkTopDown().forEach { it.setWritable(true) }
                return
            }
            if (isDirectory) {
                runCatching {
                    Files.setPosixFilePermissions(
                        toPath(),
                        setOf(
                            PosixFilePermission.OWNER_READ,
                            PosixFilePermission.OWNER_WRITE,
                            PosixFilePermission.OWNER_EXECUTE,
                        ),
                    )
                }
                listFiles()?.forEach { it.restore() }
            } else {
                runCatching {
                    Files.setPosixFilePermissions(
                        toPath(),
                        setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
                    )
                }
            }
        }
        temporaryFolder.root.restore()
    }

    private fun newTree(): File = File(temporaryFolder.root, "plugin").apply { mkdirs() }

    @Test
    fun contentHashIsStableAndDetectsChanges() {
        val tree = newTree()
        File(tree, "plugin.json").writeText("""{"id":"dev.example.test"}""")
        File(tree, "scripts").mkdirs()
        File(tree, "scripts/run.sh").writeText("#!/bin/sh\n")

        val hash = PluginIntegrity.contentHash(tree)
        assertNotNull(hash)
        assertEquals(hash, PluginIntegrity.contentHash(tree))

        // Content edits, additions, removals and renames all change the hash.
        File(tree, "scripts/run.sh").writeText("#!/bin/sh\necho hi\n")
        assertNotEquals(hash, PluginIntegrity.contentHash(tree))

        val afterEdit = PluginIntegrity.contentHash(tree)
        File(tree, "extra.txt").writeText("x")
        assertNotEquals(afterEdit, PluginIntegrity.contentHash(tree))

        File(tree, "extra.txt").delete()
        File(tree, "scripts/run.sh").renameTo(File(tree, "scripts/renamed.sh"))
        assertNotEquals(afterEdit, PluginIntegrity.contentHash(tree))
    }

    @Test
    fun contentHashRejectsUnverifiableTrees() {
        val missing = File(temporaryFolder.root, "missing")
        assertNull(PluginIntegrity.contentHash(missing))

        val tree = newTree()
        File(tree, "plugin.json").writeText("{}")
        val link = File(tree, "link")
        assumeTrue(
            FileSystems.getDefault().supportedFileAttributeViews().contains("posix") &&
                runCatching {
                    Files.createSymbolicLink(link.toPath(), File(tree, "plugin.json").toPath())
                }.isSuccess,
        )
        assertNull(PluginIntegrity.contentHash(tree))
    }

    @Test
    fun sealRemovesWriteBitsButKeepsReadAndExecute() {
        assumeTrue(FileSystems.getDefault().supportedFileAttributeViews().contains("posix"))
        val tree = newTree()
        File(tree, "plugin.json").writeText("{}")
        File(tree, "scripts").mkdirs()
        val script = File(tree, "scripts/run.sh")
        script.writeText("#!/bin/sh\n")
        Files.setPosixFilePermissions(script.toPath(), setOf(
            java.nio.file.attribute.PosixFilePermission.OWNER_READ,
            java.nio.file.attribute.PosixFilePermission.OWNER_WRITE,
            java.nio.file.attribute.PosixFilePermission.OWNER_EXECUTE,
            java.nio.file.attribute.PosixFilePermission.GROUP_WRITE,
            java.nio.file.attribute.PosixFilePermission.OTHERS_WRITE,
        ))

        PluginIntegrity.seal(tree)

        fun perms(path: File) = Files.getPosixFilePermissions(path.toPath(), LinkOption.NOFOLLOW_LINKS)
        assertFalse(perms(tree).contains(java.nio.file.attribute.PosixFilePermission.OWNER_WRITE))
        assertFalse(perms(script).contains(java.nio.file.attribute.PosixFilePermission.OWNER_WRITE))
        assertFalse(perms(script).contains(java.nio.file.attribute.PosixFilePermission.GROUP_WRITE))
        assertFalse(perms(script).contains(java.nio.file.attribute.PosixFilePermission.OTHERS_WRITE))
        assertTrue(perms(script).contains(java.nio.file.attribute.PosixFilePermission.OWNER_READ))
        assertTrue(perms(script).contains(java.nio.file.attribute.PosixFilePermission.OWNER_EXECUTE))
        // The sealed tree still hashes: sealing changes permissions, not content.
        assertNotNull(PluginIntegrity.contentHash(tree))
    }
}
