package dev.zerotermux.plugins.data

import dev.zerotermux.plugins.TermuxScriptDirectory
import java.io.File
import java.nio.file.Files
import java.nio.file.Paths
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TermuxScriptFilesTest {

    @get:Rule
    val temp = TemporaryFolder()

    private lateinit var env: File

    @Before
    fun setUp() {
        env = File(temp.root, "environments/7").apply { mkdirs() }
        val boot = File(env, "home/.termux/boot").apply { mkdirs() }
        File(boot, "b-second.sh").writeText("2")
        File(boot, "a-first.sh").writeText("1")
        File(boot, "subdir").mkdirs()
        File(env, "outside.sh").writeText("secret")
        Files.createSymbolicLink(File(boot, "c-escape.sh").toPath(), Paths.get("../../../../outside.sh"))
    }

    @Test
    fun bootDirectoryListsRegularFilesSortedByName() {
        val names = listTermuxScripts(env, TermuxScriptDirectory.Boot).map { it.name }
        assertEquals(listOf("a-first.sh", "b-second.sh"), names)
    }

    @Test
    fun listingReportsTheSizeOfEachFile() {
        val entry = listTermuxScripts(env, TermuxScriptDirectory.Boot).first()
        assertEquals("a-first.sh", entry.name)
        assertEquals(1L, entry.size)
    }

    @Test
    fun aMissingDirectoryListsNothing() {
        assertTrue(listTermuxScripts(env, TermuxScriptDirectory.Tasker).isEmpty())
    }

    @Test
    fun resolvingANameReturnsItsRegularFile() {
        val file = resolveTermuxScript(env, TermuxScriptDirectory.Boot, "a-first.sh")
        assertEquals(File(env, "home/.termux/boot/a-first.sh").canonicalPath, file?.canonicalPath)
    }

    @Test
    fun aNameWithSeparatorsOrDotsIsNeverResolved() {
        assertNull(resolveTermuxScript(env, TermuxScriptDirectory.Boot, "../../../../outside.sh"))
        assertNull(resolveTermuxScript(env, TermuxScriptDirectory.Boot, ".."))
        assertNull(resolveTermuxScript(env, TermuxScriptDirectory.Boot, "."))
        assertNull(resolveTermuxScript(env, TermuxScriptDirectory.Boot, ""))
        assertNull(resolveTermuxScript(env, TermuxScriptDirectory.Boot, "x/y"))
    }

    @Test
    fun aLinkOutOfTheEnvironmentIsNotListedNorResolved() {
        assertFalse(listTermuxScripts(env, TermuxScriptDirectory.Boot).any { it.name == "c-escape.sh" })
        assertNull(resolveTermuxScript(env, TermuxScriptDirectory.Boot, "c-escape.sh"))
    }

    @Test
    fun aSubdirectoryIsNotAScript() {
        assertFalse(listTermuxScripts(env, TermuxScriptDirectory.Boot).any { it.name == "subdir" })
    }

    @Test
    fun isScriptNameRejectsPathsAndNul() {
        assertTrue(isScriptName("a.sh"))
        assertTrue(isScriptName("..a"))
        assertFalse(isScriptName("a/b"))
        assertFalse(isScriptName("a\u0000b"))
    }

    @Test
    fun bootScriptsAreNamedByTheirGuestPath() {
        assertEquals(
            "/data/data/com.termux/files/home/.termux/boot/a.sh",
            bootScriptGuestPath("a.sh"),
        )
    }
}
