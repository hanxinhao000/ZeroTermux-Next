package dev.zerotermux.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File
import java.nio.file.Files

class GuestDirectoryTest {

    private fun bind(host: String, guest: String) = ChrootBind(host, guest)

    @Test
    fun mapsAPathInsideABindToItsGuestPath() {
        val binds = listOf(bind("/h/home", "/g/home"))
        assertEquals("/g/home/a/b", guestDirectoryOf("/h/home/a/b", binds))
    }

    @Test
    fun mapsTheBindItselfToItsGuestRoot() {
        val binds = listOf(bind("/h/home", "/g/home"))
        assertEquals("/g/home", guestDirectoryOf("/h/home", binds))
    }

    @Test
    fun longestHostPrefixWinsForNestedBinds() {
        val binds = listOf(
            bind("/h/a", "/g/a"),
            bind("/h/a/b", "/g/x"),
        )
        assertEquals("/g/x/c", guestDirectoryOf("/h/a/b/c", binds))
        assertEquals("/g/a/c", guestDirectoryOf("/h/a/c", binds))
    }

    @Test
    fun aDirectoryOnlySharingANamePrefixWithABindIsOutsideIt() {
        val binds = listOf(bind("/h/a", "/g/a"))
        assertNull(guestDirectoryOf("/h/ab", binds))
    }

    @Test
    fun aDirectoryOutsideEveryBindHasNoGuestPath() {
        val binds = listOf(bind("/h/home", "/g/home"), bind("/h/tmp", "/g/tmp"))
        assertNull(guestDirectoryOf("/storage/emulated/0", binds))
        assertNull(guestDirectoryOf("/h", binds))
    }

    @Test
    fun noBindsMapsNothing() {
        assertNull(guestDirectoryOf("/h/home", emptyList()))
    }

    @Test
    fun aTrailingSlashOnTheHostBindDoesNotChangeTheMapping() {
        val binds = listOf(bind("/h/home/", "/g/home"))
        assertEquals("/g/home/a", guestDirectoryOf("/h/home/a", binds))
    }

    @Test
    fun aRootBindHoldsEveryAbsoluteDirectory() {
        val binds = listOf(bind("/", "/g"))
        assertEquals("/g/x/y", guestDirectoryOf("/x/y", binds))
    }

    @Test
    fun aBindGivenThroughASymlinkMapsThePathProcReports() {
        val real = Files.createTempDirectory("zt-real").toFile()
        val link = File(real.parentFile, "zt-link-${real.name}")
        Files.createSymbolicLink(link.toPath(), real.toPath())
        try {
            val table = realDirectoryBinds(listOf(bind("${link.path}/home", "/g/home")))
            assertEquals("/g/home/a", guestDirectoryOf("${real.canonicalPath}/home/a", table))
        } finally {
            link.delete()
            real.delete()
        }
    }

    @Test
    fun aDirectoryUnderNoBindKeepsItsPathWhenThereAreBinds() {
        val table = realDirectoryBinds(listOf(bind("/h/home", "/g/home")))
        assertEquals("/", guestDirectoryOf("/", table))
        assertEquals("/system/bin", guestDirectoryOf("/system/bin", table))
        assertEquals("/g/home/x", guestDirectoryOf("/h/home/x", table))
    }

    @Test
    fun anEngineWithoutBindsStaysUnmapped() {
        assertNull(guestDirectoryOf("/system/bin", realDirectoryBinds(emptyList())))
    }
}
