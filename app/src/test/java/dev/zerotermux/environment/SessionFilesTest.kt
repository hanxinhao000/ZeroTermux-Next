package dev.zerotermux.environment

import dev.zerotermux.environment.data.environmentFilesPresent
import dev.zerotermux.environment.data.environmentRootfsDir
import dev.zerotermux.environment.data.rootfsReadyMarker
import dev.zerotermux.environment.data.rootfsShell
import dev.zerotermux.environment.data.termuxShell
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Which environments count as installed for terminal sessions: an environment counts only
 * when its files are really on disk, and the shell probe picks bash over sh.
 */
class SessionFilesTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private lateinit var filesDir: File

    @org.junit.Before
    fun setUp() {
        filesDir = temporaryFolder.newFolder("files")
    }

    private fun environment(runtime: RuntimeKind, id: Long = 7) = LinuxEnvironment(
        id = id,
        distribution = if (runtime == RuntimeKind.Termux) Distribution.Termux else Distribution.Debian,
        runtime = runtime,
        storageBytes = 1_000_000_000L,
        status = EnvironmentStatus.Stopped,
    )

    @Test
    fun termuxCountsOnlyOnceItsPrefixExists() {
        val termux = environment(RuntimeKind.Termux)
        assertFalse(environmentFilesPresent(filesDir, termux))
        File(filesDir, "environments/7/files/usr").mkdirs()
        assertTrue(environmentFilesPresent(filesDir, termux))
        // Another Termux environment's prefix does not count for this one.
        assertFalse(environmentFilesPresent(filesDir, environment(RuntimeKind.Termux, id = 8)))
    }

    @Test
    fun rootfsEnvironmentCountsOnlyOnceItsRootfsIsReady() {
        val env = environment(RuntimeKind.PRoot)
        assertFalse(environmentFilesPresent(filesDir, env))
        environmentRootfsDir(filesDir, env).mkdirs()
        // The directory alone is not enough: setup may never have run on it, and a session
        // must not attach to a half-configured rootfs.
        assertFalse(environmentFilesPresent(filesDir, env))
        rootfsReadyMarker(filesDir, env.id).writeText("")
        // Even with the ready marker (e.g. from 1.0.0-ep.1), missing setup files must not count.
        assertFalse(environmentFilesPresent(filesDir, env))
        val rootfs = environmentRootfsDir(filesDir, env)
        File(rootfs, "etc").mkdirs()
        File(rootfs, "etc/resolv.conf").writeText("nameserver 8.8.8.8\n")
        File(rootfs, "etc/hosts").writeText("127.0.0.1\tlocalhost\n")
        assertTrue(environmentFilesPresent(filesDir, env))
        // A different environment's rootfs does not count for this one.
        assertFalse(environmentFilesPresent(filesDir, environment(RuntimeKind.PRoot, id = 8)))
    }

    @Test
    fun avfNeverHasSessionFiles() {
        assertFalse(environmentFilesPresent(filesDir, environment(RuntimeKind.Avf)))
    }

    @Test
    fun rootfsDirSitsNextToTheEnvironmentHome() {
        val dir = environmentRootfsDir(filesDir, environment(RuntimeKind.ChrootNg, id = 9))
        assertEquals(File(filesDir, "environments/9/rootfs"), dir)
    }

    @Test
    fun termuxShellPrefersBashInsideThePrefix() {
        assertEquals("/data/data/com.termux/files/usr/bin/sh", termuxShell(filesDir, 7))
        File(filesDir, "environments/7/files/usr/bin").mkdirs()
        File(filesDir, "environments/7/files/usr/bin/bash").writeText("#!/bin/sh\n")
        assertEquals("/data/data/com.termux/files/usr/bin/bash", termuxShell(filesDir, 7))
    }

    @Test
    fun rootfsShellPrefersBashInsideTheRootfs() {
        val rootfs = temporaryFolder.newFolder("rootfs")
        assertEquals("/bin/sh", rootfsShell(rootfs))
        File(rootfs, "bin").mkdirs()
        File(rootfs, "bin/bash").writeText("#!/bin/sh\n")
        assertEquals("/bin/bash", rootfsShell(rootfs))
    }
}
