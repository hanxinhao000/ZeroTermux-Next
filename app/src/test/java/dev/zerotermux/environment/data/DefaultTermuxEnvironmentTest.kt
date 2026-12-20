package dev.zerotermux.environment.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class DefaultTermuxEnvironmentTest {

    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun `the last opened installed environment is the default`() {
        assertEquals(3L, pickDefaultTermuxId(lastOpened = 3L, installed = listOf(1L, 2L, 3L)))
    }

    @Test
    fun `a last opened environment that is gone falls back to the earliest installed one`() {
        assertEquals(1L, pickDefaultTermuxId(lastOpened = 9L, installed = listOf(2L, 1L)))
    }

    @Test
    fun `no record falls back to the earliest installed environment`() {
        assertEquals(1L, pickDefaultTermuxId(lastOpened = null, installed = listOf(2L, 1L)))
    }

    @Test
    fun `no installed Termux environment gives none`() {
        assertNull(pickDefaultTermuxId(lastOpened = 1L, installed = emptyList()))
        assertNull(pickDefaultTermuxId(lastOpened = null, installed = emptyList()))
    }

    @Test
    fun `the files directory rule reads the record and the installed prefixes`() {
        val files = folder.newFolder("files")
        assertNull(defaultTermuxId(files))

        installPrefix(files, 2L)
        installPrefix(files, 5L)
        assertEquals(2L, defaultTermuxId(files))

        recordLastOpenedTermux(files, 5L)
        assertEquals(5L, defaultTermuxId(files))

        File(files, "environments/5/files/usr").deleteRecursively()
        assertEquals(2L, defaultTermuxId(files))
    }

    private fun installPrefix(files: File, id: Long) {
        File(files, "environments/$id/files/usr").mkdirs()
    }
}
