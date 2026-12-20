package dev.zerotermux.environment.data

import java.io.File
import java.nio.file.Files
import java.nio.file.Paths
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class GuestPathLookupTest {

    @get:Rule
    val temp = TemporaryFolder()

    private lateinit var env: File
    private lateinit var lookup: GuestPathLookup

    private val files = "/data/data/com.termux/files"
    private val home = "$files/home"
    private val cache = "/data/data/com.termux/cache"

    @Before
    fun setUp() {
        env = File(temp.root, "environments/7").apply { mkdirs() }
        File(env, "files/usr/bin").mkdirs()
        File(env, "files/usr/bin/bash").writeText("bash")
        File(env, "files/home/dir").mkdirs()
        File(env, "files/home/a.jpg").writeText("photo")
        File(env, "tcache").mkdirs()
        File(env, "tcache/x").writeText("cached")
        lookup = GuestPathLookup(env)
    }

    private fun link(path: String, target: String) {
        Files.createSymbolicLink(File(env, path).toPath(), Paths.get(target))
    }

    private fun existing(path: String) = GuestLookup.Existing(File(env, path))

    @Test
    fun absoluteGuestPathNamesTheFileInside() {
        assertEquals(existing("files/home/a.jpg"), lookup.lookup("$home/a.jpg"))
    }

    @Test
    fun relativePathResolvesAgainstTheWorkingDirectory() {
        assertEquals(existing("files/home/a.jpg"), lookup.lookup("a.jpg", home))
        assertEquals(existing("files/home/dir"), lookup.lookup("dir", home))
    }

    @Test
    fun missingLastComponentIsCreatableWhenItsParentExists() {
        val result = lookup.lookup("$home/new.txt")
        assertEquals(GuestLookup.Creatable(File(env, "files/home/new.txt")), result)
    }

    @Test
    fun missingIntermediateComponentIsMissing() {
        assertEquals(GuestLookup.Missing, lookup.lookup("$home/nodir/new.txt"))
    }

    @Test
    fun fileUsedAsDirectoryIsMissing() {
        assertEquals(GuestLookup.Missing, lookup.lookup("$home/a.jpg/x"))
    }

    @Test
    fun dotDotInsideTheEnvironmentIsFollowed() {
        assertEquals(existing("files/usr/bin/bash"), lookup.lookup("$home/../usr/bin/bash"))
    }

    @Test
    fun dotDotAboveTheRootIsRefused() {
        assertEquals(GuestLookup.Refused, lookup.lookup("$files/../x"))
        assertEquals(GuestLookup.Refused, lookup.lookup("$home/../../x"))
        assertEquals(GuestLookup.Refused, lookup.lookup("$cache/../x"))
    }

    @Test
    fun pathsOutsideTheRootsAreRefused() {
        assertEquals(GuestLookup.Refused, lookup.lookup("/sdcard/a.jpg"))
        assertEquals(GuestLookup.Refused, lookup.lookup("/data/data/com.termux/filesX/x"))
        assertEquals(GuestLookup.Refused, lookup.lookup("/data/data/com.termux/files2/home/x"))
        assertEquals(GuestLookup.Refused, lookup.lookup("a.jpg", "/sdcard"))
    }

    @Test
    fun cacheRootMapsToTheEnvironmentCache() {
        assertEquals(existing("tcache/x"), lookup.lookup("$cache/x"))
        assertEquals(GuestLookup.Creatable(File(env, "tcache/y")), lookup.lookup("$cache/y"))
    }

    @Test
    fun relativeLinkInsideTheEnvironmentIsFollowed() {
        link("files/home/sh", "../usr/bin/bash")
        assertEquals(existing("files/usr/bin/bash"), lookup.lookup("$home/sh"))
    }

    @Test
    fun absoluteGuestLinkIsMappedBackIntoTheEnvironment() {
        link("files/usr/bin/sh", "$files/usr/bin/bash")
        assertEquals(existing("files/usr/bin/bash"), lookup.lookup("$files/usr/bin/sh"))
    }

    @Test
    fun linkToTheCacheRootIsFollowedIntoTheCache() {
        link("files/home/c", "$cache/x")
        assertEquals(existing("tcache/x"), lookup.lookup("$home/c"))
    }

    @Test
    fun linkToAHostPathIsRefused() {
        link("files/home/host", "/system/bin/sh")
        assertEquals(GuestLookup.Refused, lookup.lookup("$home/host"))
    }

    @Test
    fun relativeLinkThatClimbsOutIsRefused() {
        link("files/home/esc", "../../../outside")
        assertEquals(GuestLookup.Refused, lookup.lookup("$home/esc"))
    }

    @Test
    fun linkCycleIsRefused() {
        link("files/home/loop1", "loop2")
        link("files/home/loop2", "loop1")
        assertEquals(GuestLookup.Refused, lookup.lookup("$home/loop1"))
    }

    @Test
    fun writeThroughALinkedDirectoryCreatesInsideIt() {
        link("files/home/ulink", "$files/usr")
        assertEquals(GuestLookup.Creatable(File(env, "files/usr/new")), lookup.lookup("$home/ulink/new"))
    }

    @Test
    fun danglingLinkInsideTheEnvironmentIsCreatableThere() {
        link("files/home/dangle", "../missing")
        val result = lookup.lookup("$home/dangle")
        assertTrue(result is GuestLookup.Creatable)
        assertEquals(File(env, "files/missing").canonicalPath, (result as GuestLookup.Creatable).file.canonicalPath)
    }
}
