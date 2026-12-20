package dev.zerotermux.environment.data

import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

class TermuxStorageTest {
    private lateinit var root: File

    @Before
    fun setUp() {
        root = Files.createTempDirectory("termux-storage").toFile()
    }

    @After
    fun tearDown() {
        root.deleteRecursively()
    }

    private fun links(audiobooks: String? = "/s/Audiobooks", external: List<String?> = listOf("/s/Android/data/x/files"), media: List<String?> = listOf("/s/Android/media/x")) =
        termuxStorageLinks("/s", "/s/Documents", "/s/Download", "/s/DCIM", "/s/Pictures", "/s/Music", "/s/Movies", "/s/Podcasts", audiobooks, external, media)

    @Test
    fun linkNamesMatchTheOfficialSetupInOrder() {
        assertEquals(
            listOf("shared", "documents", "downloads", "dcim", "pictures", "music", "movies", "podcasts", "audiobooks", "external-0", "media-0"),
            links().map { it.name },
        )
        assertEquals("/s/Download", links().first { it.name == "downloads" }.target)
    }

    @Test
    fun audiobooksIsOmittedWhereThePlatformHasNone() {
        assertFalse(links(audiobooks = null).any { it.name == "audiobooks" })
    }

    @Test
    fun anUnmountedVolumeMakesNoLinkButKeepsTheIndex() {
        val names = links(external = listOf("/s/a", null, "/s/c"), media = listOf(null, "/m1")).map { it.name }
        assertTrue("external-0" in names && "external-2" in names)
        assertFalse("external-1" in names)
        assertEquals(listOf("media-1"), names.filter { it.startsWith("media-") })
    }

    @Test
    fun noExtraVolumesMeansOnlyTheBaseLinks() {
        assertEquals(9, links(external = emptyList(), media = emptyList()).size)
    }

    @Test
    fun setupCreatesEveryLinkWithItsTarget() {
        val storage = File(root, "home/storage")
        assertEquals(TermuxStorageResult.Done, setupTermuxStorage(storage, links()))
        val shared = File(storage, "shared").toPath()
        assertTrue(Files.isSymbolicLink(shared))
        assertEquals("/s", Files.readSymbolicLink(shared).toString())
        assertEquals(11, storage.listFiles()!!.size)
    }

    @Test
    fun setupReplacesWhatWasThereWithoutTouchingLinkTargets() {
        val phone = File(root, "phone").apply { mkdirs() }
        File(phone, "photo.jpg").writeText("keep")
        val storage = File(root, "home/storage").apply { mkdirs() }
        val made = runCatching { Files.createSymbolicLink(File(storage, "shared").toPath(), phone.toPath()) }
        assumeTrue(made.isSuccess)
        File(storage, "stale-dir/inner").mkdirs()
        File(storage, "stale-file").writeText("x")
        assertEquals(TermuxStorageResult.Done, setupTermuxStorage(storage, links()))
        assertEquals("keep", File(phone, "photo.jpg").readText())
        assertFalse(File(storage, "stale-dir").exists())
        assertFalse(File(storage, "stale-file").exists())
        assertEquals("/s", Files.readSymbolicLink(File(storage, "shared").toPath()).toString())
    }

    @Test
    fun aFileOrLinkWhereTheDirectoryShouldBeIsReplaced() {
        val storage = File(root, "storage")
        storage.writeText("not a dir")
        assertEquals(TermuxStorageResult.Done, setupTermuxStorage(storage, links()))
        assertTrue(storage.isDirectory)
        val phone = File(root, "phone").apply { mkdirs() }
        File(phone, "a").writeText("keep")
        val other = File(root, "other")
        assumeTrue(runCatching { Files.createSymbolicLink(other.toPath(), phone.toPath()) }.isSuccess)
        assertEquals(TermuxStorageResult.Done, setupTermuxStorage(other, links()))
        assertTrue(Files.isDirectory(other.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS))
        assertEquals("keep", File(phone, "a").readText())
    }

    @Test
    fun setupReportsFailureInsteadOfThrowing() {
        val blocker = File(root, "blocker").apply { writeText("file") }
        val result = setupTermuxStorage(File(blocker, "storage"), links())
        assertTrue(result is TermuxStorageResult.Failed)
    }

    @Test
    fun rerunningGivesTheSameResult() {
        val storage = File(root, "storage")
        setupTermuxStorage(storage, links())
        assertEquals(TermuxStorageResult.Done, setupTermuxStorage(storage, links(audiobooks = null)))
        assertEquals(10, storage.listFiles()!!.size)
    }

    @Test
    fun aRequestWaitsUntilClearedAndANewerRequestSurvivesAnOldClear() {
        assertNull(TermuxStorageRequests.pending.value)
        TermuxStorageRequests.request(4)
        assertEquals(4L, TermuxStorageRequests.pending.value)
        TermuxStorageRequests.request(5)
        TermuxStorageRequests.clear(4)
        assertEquals(5L, TermuxStorageRequests.pending.value)
        TermuxStorageRequests.clear(5)
        assertNull(TermuxStorageRequests.pending.value)
    }
}
