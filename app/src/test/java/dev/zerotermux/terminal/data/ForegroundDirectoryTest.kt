package dev.zerotermux.terminal.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class ForegroundDirectoryTest {

    /** A stat line whose tpgid (field 8) is [tpgid]; the fields before it follow procfs. */
    private fun stat(comm: String, tpgid: Int) =
        "1234 ($comm) S 1200 1234 1234 34817 $tpgid 4194560 1500 0 0 0 10 4 0 0 20 0 1 0 100 0 0"

    @Test
    fun readsTheForegroundProcessGroupFromTheStat() {
        assertEquals(1300, foregroundProcessGroup(stat("bash", 1300)))
    }

    @Test
    fun commandNamesWithSpacesAndParenthesesDoNotShiftTheFields() {
        assertEquals(1300, foregroundProcessGroup(stat("my (odd) name", 1300)))
    }

    @Test
    fun aProcessWithoutAControllingTerminalHasNoForegroundGroup() {
        assertNull(foregroundProcessGroup(stat("bash", -1)))
        assertNull(foregroundProcessGroup(stat("bash", 0)))
    }

    @Test
    fun aTruncatedStatHasNoForegroundGroup() {
        assertNull(foregroundProcessGroup("1234 (bash) S 1200"))
        assertNull(foregroundProcessGroup("1234 (bash)"))
    }

    @Test
    fun anExitedProcessIsNeverRead() {
        var readStat = false
        var readCwd = false
        val result = foregroundHostDirectory(
            exited = true,
            pid = 1234,
            readStat = { readStat = true; stat("bash", 1300) },
            readCwd = { readCwd = true; "/h/home/a" },
        )
        assertNull(result)
        assertFalse(readStat)
        assertFalse(readCwd)
    }

    @Test
    fun theCwdIsReadFromTheForegroundGroupNotTheEngineProcess() {
        val asked = mutableListOf<Int>()
        val result = foregroundHostDirectory(
            exited = false,
            pid = 1234,
            readStat = { stat("bash", 1300) },
            readCwd = { asked += it; "/h/home/a/b" },
        )
        assertEquals("/h/home/a/b", result)
        assertEquals(listOf(1300), asked)
    }

    @Test
    fun anUnreadableStatOrCwdGivesNothing() {
        assertNull(foregroundHostDirectory(false, 1234, { null }, { "/h/home" }))
        assertNull(foregroundHostDirectory(false, 1234, { stat("bash", 1300) }, { null }))
        assertNull(foregroundHostDirectory(false, 1234, { stat("bash", -1) }, { "/h/home" }))
    }

    @Test
    fun aNewSessionWithoutACurrentSessionDoesNotLookAnythingUp() {
        var looked = false
        val result = newSessionDirectory(null) {
            looked = true
            "/h/home"
        }
        assertNull(result)
        assertFalse(looked)
    }

    @Test
    fun aNewSessionTakesTheCurrentSessionsDirectory() {
        assertEquals("/h/home/a", newSessionDirectory(7L) { if (it == 7L) "/h/home/a" else null })
        assertNull(newSessionDirectory(7L) { null })
    }
}
