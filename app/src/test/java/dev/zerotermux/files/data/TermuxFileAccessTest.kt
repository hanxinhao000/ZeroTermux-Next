package dev.zerotermux.files.data

import dev.zerotermux.environment.Distribution
import dev.zerotermux.environment.EnvironmentStatus
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.RuntimeKind
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TermuxFileAccessTest {
    @get:Rule
    val temp = TemporaryFolder()

    private fun env(id: Long, used: Long?, runtime: RuntimeKind = RuntimeKind.Termux) = LinuxEnvironment(
        id = id, distribution = Distribution.Termux, runtime = runtime,
        status = EnvironmentStatus.Stopped, lastUsedAt = used,
    )

    @Test
    fun `the default environment is the installed Termux one used most recently`() {
        val records = listOf(env(1, 10), env(2, 30), env(3, 20), env(4, 99, RuntimeKind.PRoot))
        assertEquals(2L, defaultTermuxEnvironment(records) { true }?.id)
        assertEquals(3L, defaultTermuxEnvironment(records) { it != 2L }?.id)
    }

    @Test
    fun `ties and never used environments fall to the earliest created`() {
        assertEquals(1L, defaultTermuxEnvironment(listOf(env(2, null), env(1, null))) { true }?.id)
        assertEquals(1L, defaultTermuxEnvironment(listOf(env(2, 5), env(1, 5))) { true }?.id)
        assertEquals(2L, defaultTermuxEnvironment(listOf(env(2, 1), env(1, null))) { true }?.id)
    }

    @Test
    fun `no installed Termux environment gives none`() {
        assertNull(defaultTermuxEnvironment(emptyList()) { true })
        assertNull(defaultTermuxEnvironment(listOf(env(1, 1))) { false })
        assertNull(defaultTermuxEnvironment(listOf(env(1, 1, RuntimeKind.PRoot))) { true })
    }

    private class Fixture(val files: File, val storage: File, val access: TermuxFileAccess) {
        val home get() = access.home
    }

    private fun fixture(): Fixture {
        val files = temp.newFolder("files")
        val storage = temp.newFolder("storage")
        val environment = env(7, 1)
        File(files, "environments/7/usr").mkdirs()
        File(files, "environments/7/home").mkdirs()
        return Fixture(files, storage, TermuxFileAccess(files, environment, storage))
    }

    @Test
    fun `guest paths in home, usr and phone storage map to host files`() {
        val f = fixture()
        File(f.home, "a.txt").writeText("a")
        File(f.files, "environments/7/usr/bin").mkdirs()
        File(f.files, "environments/7/usr/bin/sh").writeText("#")
        File(f.storage, "Pic.jpg").writeText("p")
        val base = "/data/data/com.termux/files"
        assertEquals(File(f.home, "a.txt").canonicalFile, f.access.hostFile("$base/home/a.txt")?.canonicalFile)
        assertTrue(f.access.hostFile("$base/usr/bin/sh")?.isFile == true)
        assertTrue(f.access.hostFile("/storage/emulated/0/Pic.jpg")?.isFile == true)
        assertTrue(f.access.hostFile("/sdcard/Pic.jpg")?.isFile == true)
    }

    @Test
    fun `paths outside the environment and phone storage are refused`() {
        val f = fixture()
        File(f.files, "secret").writeText("s")
        assertNull(f.access.hostFile("/data/data/com.termux/files/home/../../secret"))
        assertNull(f.access.hostFile("/data/data/com.termux/files/../secret"))
        assertNull(f.access.hostFile("/etc/hosts"))
        assertNull(f.access.hostFile("/data/data/dev.zerotermux/files/secret"))
        assertNull(f.access.hostFile("relative/path"))
    }

    @Test
    fun `a guest link to the prefix resolves, and a link out of the mounts does not`() {
        val f = fixture()
        File(f.files, "environments/7/usr/etc").mkdirs()
        File(f.files, "environments/7/usr/etc/motd").writeText("m")
        Files.createSymbolicLink(File(f.home, "motd").toPath(), File("/data/data/com.termux/files/usr/etc/motd").toPath())
        val outside = temp.newFile("outside.txt")
        Files.createSymbolicLink(File(f.home, "leak").toPath(), outside.toPath())
        assertTrue(f.access.hostFile("/data/data/com.termux/files/home/motd")?.isFile == true)
        assertNull(f.access.hostFile("/data/data/com.termux/files/home/leak"))
    }

    @Test
    fun `a missing file has no host file`() {
        assertNull(fixture().access.hostFile("/data/data/com.termux/files/home/none"))
    }

    private fun properties(f: Fixture, text: String, path: String = ".termux/termux.properties") {
        File(f.home, path).apply { parentFile.mkdirs() }.writeText(text)
    }

    @Test
    fun `allow-external-apps is false until the file says true`() {
        val f = fixture()
        assertFalse(f.access.externalAppsAllowed())
        properties(f, "allow-external-apps=true\n")
        assertTrue(f.access.externalAppsAllowed())
        properties(f, "# allow-external-apps=true\n")
        assertFalse(f.access.externalAppsAllowed())
        properties(f, "allow-external-apps=TRUE\n")
        assertTrue(f.access.externalAppsAllowed())
        properties(f, "allow-external-apps=yes\n")
        assertFalse(f.access.externalAppsAllowed())
    }

    @Test
    fun `the config directory is read only when the first file is absent`() {
        val f = fixture()
        properties(f, "disable-file-share-receiver=true\n", ".config/termux/termux.properties")
        assertTrue(f.access.disabled(DISABLE_FILE_SHARE_RECEIVER))
        properties(f, "disable-file-share-receiver=false\n")
        assertFalse(f.access.disabled(DISABLE_FILE_SHARE_RECEIVER))
    }

    @Test
    fun `the two disable keys are independent`() {
        val f = fixture()
        properties(f, "disable-file-view-receiver = true\n")
        assertFalse(f.access.disabled(DISABLE_FILE_SHARE_RECEIVER))
        assertTrue(f.access.disabled(DISABLE_FILE_VIEW_RECEIVER))
    }

    @Test
    fun `property files open read only, other files as asked`() {
        val f = fixture()
        val prop = File(f.home, ".termux/termux.properties").apply { parentFile.mkdirs(); writeText("") }
        val other = File(f.home, "a.txt").apply { writeText("") }
        assertEquals("r", effectiveMode(f.home, prop, "rw"))
        assertEquals("r", effectiveMode(f.home, File(f.home, ".config/termux/termux.float.properties"), "w"))
        assertEquals("rw", effectiveMode(f.home, other, "rw"))
    }

    @Test
    fun `guest home paths use the environment's names`() {
        val f = fixture()
        assertEquals("/data/data/com.termux/files/home/bin/x", f.access.guestHomePath(File(f.home, "bin/x")))
    }

    @Test
    fun `editor and url opener scripts are found only when they exist`() {
        val f = fixture()
        assertNull(f.access.editorScript())
        assertNull(f.access.urlOpenerScript())
        File(f.home, "bin").mkdirs()
        File(f.home, "bin/termux-file-editor").writeText("#!/bin/sh")
        assertTrue(f.access.editorScript() != null)
        assertNull(f.access.urlOpenerScript())
    }
}
