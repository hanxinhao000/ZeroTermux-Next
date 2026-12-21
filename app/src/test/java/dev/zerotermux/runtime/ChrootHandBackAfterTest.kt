package dev.zerotermux.runtime

import dev.zerotermux.runtime.data.ChrootLaunch
import dev.zerotermux.runtime.data.ZtRoot
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test

/** A root script's own exit status survives the ownership hand-back that follows it. */
class ChrootHandBackAfterTest {
    private val paths = RuntimePaths(
        nativeLibraryDir = "/data/app/lib",
        filesDir = "/data/app/files",
        prootTempDir = "/data/app/files/tmp",
        chrootNgTempDir = "/data/app/files/cng-tmp",
        suPath = "/system/bin/su",
        environment = mapOf("PATH" to "/system/bin:/system/xbin"),
        termuxApp = TEST_TERMUX_APP,
    )

    @Test
    fun `the command runs first, its status is kept, and the data directory goes back to the app`() {
        val script = ChrootLaunch.handBackAfter(ZtRoot.programPath(paths), "exec ruri /x 'a b'\n", "/data/plugin data/it's", "/data/app")
        val lines = script.trimEnd().lines()
        // One block, parsed before it runs, so the command's stdin is untouched by the shell.
        assertEquals(
            listOf(
                "{",
                "ruri /x 'a b'",
                "s=\$?",
                "/data/app/lib/libztroot.so chown-tree '/data/plugin data/it'\\''s' --like /data/app >/dev/null",
                "exit \$s",
                "}",
            ),
            lines,
        )
    }

    @Test
    fun `a script without exec is wrapped the same way`() {
        val script = ChrootLaunch.handBackAfter(ZtRoot.programPath(paths), "sh run.sh\n", "/d", "/a")
        assertEquals("sh run.sh", script.lines()[1])
    }

    @Test
    fun `the conditional hand-back runs only for a directory that exists and takes the app's owner and label`() {
        val lines = ChrootLaunch.handBackIfPresent(paths, "/f/plugin-data", "/f").lines()
        assertEquals("if [ -d /f/plugin-data ]; then", lines[0])
        assertEquals("/data/app/lib/libztroot.so chown-tree /f/plugin-data --like /f", lines[1])
        assertEquals("fi", lines[2])
    }

    @Test
    fun `a recorded script is wrapped after recording so its closing exec line is still found`() {
        val program = ZtRoot.programPath(paths)
        val recorded = ZtRoot.recordExec(program, "exec ruri /x\n", File("/r"), File("/y"))
        val lines = ChrootLaunch.handBackAfter(program, recorded, "/d", "/a").trimEnd().lines()
        assertEquals("{", lines.first())
        assertEquals("}", lines.last())
        assertTrue(lines[1].startsWith("$program exec-record /r --ready /y -- ruri /x"))
    }

    @Test
    fun `a hand-back block is not a script the recording accepts`() {
        val wrapped = ChrootLaunch.handBackAfter(ZtRoot.programPath(paths), "exec ruri /x\n", "/d", "/a")
        assertThrows(IllegalArgumentException::class.java) {
            ZtRoot.recordExec(ZtRoot.programPath(paths), wrapped, File("/r"), File("/y"))
        }
    }
}
