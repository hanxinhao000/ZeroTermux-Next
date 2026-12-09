package dev.zerotermux.runtime

import java.io.File
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import dev.zerotermux.runtime.data.RootfsSetup

class RootfsSetupTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private fun assumePosix() {
        assumeTrue(
            "posix permissions need a POSIX filesystem",
            FileSystems.getDefault().supportedFileAttributeViews().contains("posix"),
        )
    }

    @Test
    fun setupWritesResolvConfAndHosts() {
        val rootfs = temporaryFolder.newFolder("rootfs")
        assertEquals(listOf("/etc/resolv.conf", "/etc/hosts"), RootfsSetup.configure(rootfs))
        assertEquals(
            "nameserver 8.8.8.8\nnameserver 1.1.1.1\n",
            File(rootfs, "etc/resolv.conf").readText(),
        )
        assertEquals(
            "127.0.0.1\tlocalhost\n::1\tlocalhost ip6-localhost ip6-loopback\n",
            File(rootfs, "etc/hosts").readText(),
        )
    }

    @Test
    fun setupWritesWorldReadableFiles() {
        assumePosix()
        val rootfs = temporaryFolder.newFolder("rootfs")
        RootfsSetup.configure(rootfs)
        // The chroot ownership restore chowns the whole tree to root; a private-umask
        // 0600 would become root:root 0600 and lock every non-root guest user out.
        listOf("etc/resolv.conf", "etc/hosts").forEach { path ->
            assertEquals(
                PosixFilePermissions.fromString("rw-r--r--"),
                Files.getPosixFilePermissions(File(rootfs, path).toPath()),
            )
        }
    }

    @Test
    fun setupReplacesSymlinkedResolvConfWithoutTouchingItsTarget() {
        val rootfs = temporaryFolder.newFolder("rootfs")
        val etc = File(rootfs, "etc").apply { mkdirs() }
        val target = File(temporaryFolder.root, "systemd-resolv.conf")
            .apply { writeText("nameserver 127.0.0.53\n") }
        Files.createSymbolicLink(File(etc, "resolv.conf").toPath(), target.toPath())

        RootfsSetup.configure(rootfs)

        val resolv = File(etc, "resolv.conf")
        assertFalse(Files.isSymbolicLink(resolv.toPath()))
        assertEquals("nameserver 8.8.8.8\nnameserver 1.1.1.1\n", resolv.readText())
        assertEquals("nameserver 127.0.0.53\n", target.readText())
    }

    @Test
    fun setupOverwritesExistingFiles() {
        val rootfs = temporaryFolder.newFolder("rootfs")
        val etc = File(rootfs, "etc").apply { mkdirs() }
        File(etc, "resolv.conf").writeText("nameserver 192.168.1.1\n")
        File(etc, "hosts").writeText("127.0.0.1 oldname\n")

        RootfsSetup.configure(rootfs)

        assertEquals("nameserver 8.8.8.8\nnameserver 1.1.1.1\n", File(etc, "resolv.conf").readText())
        assertEquals(
            "127.0.0.1\tlocalhost\n::1\tlocalhost ip6-localhost ip6-loopback\n",
            File(etc, "hosts").readText(),
        )
    }
}
