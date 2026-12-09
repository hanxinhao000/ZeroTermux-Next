package dev.zerotermux.runtime

import dev.zerotermux.runtime.data.GuestGroup
import dev.zerotermux.runtime.data.RootfsSetup
import java.io.File
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RootfsSetupTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private fun assumePosix() {
        assumeTrue(
            "posix permissions need a POSIX filesystem",
            FileSystems.getDefault().supportedFileAttributeViews().contains("posix"),
        )
    }

    private fun configure(
        rootfs: File,
        userName: String? = null,
        groups: List<GuestGroup> = emptyList(),
        archLinux: Boolean = false,
    ) = RootfsSetup.configure(rootfs, userName, groups, archLinux)

    @Test
    fun setupWritesResolvConfAndHosts() {
        val rootfs = temporaryFolder.newFolder("rootfs")
        assertEquals(listOf("/etc/resolv.conf", "/etc/hosts"), configure(rootfs))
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
        configure(rootfs)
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

        configure(rootfs)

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

        configure(rootfs)

        assertEquals("nameserver 8.8.8.8\nnameserver 1.1.1.1\n", File(etc, "resolv.conf").readText())
        assertEquals(
            "127.0.0.1\tlocalhost\n::1\tlocalhost ip6-localhost ip6-loopback\n",
            File(etc, "hosts").readText(),
        )
    }

    // region /etc/group aid entries

    @Test
    fun setupAppendsAidGroupEntries() {
        val rootfs = temporaryFolder.newFolder("rootfs")
        val etc = File(rootfs, "etc").apply { mkdirs() }
        File(etc, "group").writeText("root:x:0:\ndaemon:x:1:\n")

        val written = configure(
            rootfs,
            userName = "u0_a208",
            groups = listOf(GuestGroup(3003, "inet"), GuestGroup(1015, "sdcard_rw")),
        )

        assertTrue("/etc/group" in written)
        assertEquals(
            "root:x:0:\ndaemon:x:1:\n" +
                "aid_inet:x:3003:root,aid_u0_a208\n" +
                "aid_sdcard_rw:x:1015:root,aid_u0_a208\n",
            File(etc, "group").readText(),
        )
    }

    @Test
    fun setupGroupEntriesWithoutUserNameKeepRootOnly() {
        val rootfs = temporaryFolder.newFolder("rootfs")
        val etc = File(rootfs, "etc").apply { mkdirs() }
        File(etc, "group").writeText("root:x:0:\n")

        configure(rootfs, groups = listOf(GuestGroup(3003, "inet")))

        assertEquals(
            "root:x:0:\naid_inet:x:3003:root\n",
            File(etc, "group").readText(),
        )
    }

    @Test
    fun setupGroupEntriesAreIdempotent() {
        val rootfs = temporaryFolder.newFolder("rootfs")
        val etc = File(rootfs, "etc").apply { mkdirs() }
        File(etc, "group").writeText("root:x:0:\n")
        val groups = listOf(GuestGroup(3003, "inet"))

        configure(rootfs, userName = "u0_a208", groups = groups)
        val second = configure(rootfs, userName = "u0_a208", groups = groups)

        assertFalse("/etc/group" in second)
        assertEquals(
            "root:x:0:\naid_inet:x:3003:root,aid_u0_a208\n",
            File(etc, "group").readText(),
        )
    }

    @Test
    fun setupLeavesMissingGroupFileAlone() {
        val rootfs = temporaryFolder.newFolder("rootfs")
        File(rootfs, "etc").mkdirs()

        val written = configure(rootfs, groups = listOf(GuestGroup(3003, "inet")))

        assertFalse("/etc/group" in written)
        assertFalse(File(rootfs, "etc/group").exists())
    }

    @Test
    fun setupReplacesSymlinkedGroupFileWithItsContent() {
        val rootfs = temporaryFolder.newFolder("rootfs")
        val etc = File(rootfs, "etc").apply { mkdirs() }
        val target = File(temporaryFolder.root, "vendor-group")
            .apply { writeText("vendor:x:100:\n") }
        Files.createSymbolicLink(File(etc, "group").toPath(), target.toPath())

        configure(rootfs, userName = "u0_a1", groups = listOf(GuestGroup(3003, "inet")))

        val group = File(etc, "group")
        assertFalse(Files.isSymbolicLink(group.toPath()))
        assertEquals(
            "vendor:x:100:\naid_inet:x:3003:root,aid_u0_a1\n",
            group.readText(),
        )
        assertEquals("vendor:x:100:\n", target.readText())
    }

    // endregion

    // region Arch pacman.conf

    private fun archRootfs(pacmanConf: String?): File {
        val rootfs = temporaryFolder.newFolder("arch")
        if (pacmanConf != null) {
            File(rootfs, "etc").mkdirs()
            File(rootfs, "etc/pacman.conf").writeText(pacmanConf)
        }
        return rootfs
    }

    @Test
    fun archSetupUncommentsSandboxSwitches() {
        val pacmanConf = """
            [options]
            HoldPkg = pacman glibc
            #DisableSandboxFilesystem
            #DisableSandboxSyscalls
            [custom]
            Server = https://example.invalid
        """.trimIndent() + "\n"
        val rootfs = archRootfs(pacmanConf)

        val written = configure(rootfs, archLinux = true)

        assertTrue("/etc/pacman.conf" in written)
        val updated = File(rootfs, "etc/pacman.conf").readText()
        assertTrue("DisableSandboxFilesystem\n" in updated)
        assertTrue("DisableSandboxSyscalls\n" in updated)
        assertFalse("#DisableSandboxFilesystem" in updated)
        assertFalse("#DisableSandboxSyscalls" in updated)
        // The rest of the file is untouched.
        assertTrue("[custom]\nServer = https://example.invalid" in updated)
    }

    @Test
    fun archSetupInsertsMissingSwitchesUnderOptions() {
        val pacmanConf = "[options]\nHoldPkg = pacman glibc\n[custom]\nServer = x\n"
        val rootfs = archRootfs(pacmanConf)

        configure(rootfs, archLinux = true)

        val updated = File(rootfs, "etc/pacman.conf").readText()
        assertEquals(
            "[options]\nDisableSandboxFilesystem\nDisableSandboxSyscalls\n" +
                "HoldPkg = pacman glibc\n[custom]\nServer = x\n",
            updated,
        )
    }

    @Test
    fun archSetupAddsOptionsSectionWhenAbsent() {
        val pacmanConf = "# just a comment\n[custom]\nServer = x\n"
        val rootfs = archRootfs(pacmanConf)

        configure(rootfs, archLinux = true)

        assertEquals(
            "[options]\nDisableSandboxFilesystem\nDisableSandboxSyscalls\n" + pacmanConf,
            File(rootfs, "etc/pacman.conf").readText(),
        )
    }

    @Test
    fun archSetupNormalizesAlreadyEnabledSwitches() {
        // An uncommented line with a trailing value still ends up as the bare switch.
        val pacmanConf = "[options]\nDisableSandboxFilesystem = false\n# DisableSandboxSyscalls extra\n"
        val rootfs = archRootfs(pacmanConf)

        configure(rootfs, archLinux = true)

        assertEquals(
            "[options]\nDisableSandboxFilesystem\nDisableSandboxSyscalls\n",
            File(rootfs, "etc/pacman.conf").readText(),
        )
    }

    @Test
    fun archSetupSkipsAlreadyConfiguredPacmanConf() {
        val pacmanConf = "[options]\nDisableSandboxFilesystem\nDisableSandboxSyscalls\n"
        val rootfs = archRootfs(pacmanConf)

        val written = configure(rootfs, archLinux = true)

        assertFalse("/etc/pacman.conf" in written)
        assertEquals(pacmanConf, File(rootfs, "etc/pacman.conf").readText())
    }

    @Test
    fun nonArchSetupLeavesPacmanConfAlone() {
        val pacmanConf = "[options]\n#DisableSandboxFilesystem\n#DisableSandboxSyscalls\n"
        val rootfs = archRootfs(pacmanConf)

        val written = configure(rootfs, archLinux = false)

        assertFalse("/etc/pacman.conf" in written)
        assertEquals(pacmanConf, File(rootfs, "etc/pacman.conf").readText())
    }

    @Test
    fun archSetupWithoutPacmanConfIsSkipped() {
        val rootfs = archRootfs(null)

        val written = configure(rootfs, archLinux = true)

        assertFalse("/etc/pacman.conf" in written)
        assertFalse(File(rootfs, "etc/pacman.conf").exists())
    }

    // endregion
}
