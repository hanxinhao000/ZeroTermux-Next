package dev.zerotermux.runtime

import dev.zerotermux.runtime.data.ChrootLaunch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** A root script's own exit status survives the ownership hand-back that follows it. */
class ChrootHandBackAfterTest {
    @Test
    fun `the command runs first, its status is kept, and the data directory goes back to the app`() {
        val script = ChrootLaunch.handBackAfter("exec ruri /x 'a b'\n", "/data/plugin data/it's", "/data/app")
        val lines = script.trimEnd().lines()
        // One block, parsed before it runs, so the command's stdin is untouched by the shell.
        assertEquals("{", lines.first())
        assertEquals("}", lines.last())
        assertEquals("ruri /x 'a b'", lines[1])
        assertEquals("s=\$?", lines[2])
        assertTrue(lines[3].startsWith("chown -hR "))
        assertTrue("/data/plugin data/it'\\''s" in lines[3])
        assertTrue(lines[4].startsWith("chcon -hR "))
        assertEquals("exit \$s", lines[5])
    }

    @Test
    fun `a script without exec is wrapped the same way`() {
        val script = ChrootLaunch.handBackAfter("sh run.sh\n", "/d", "/a")
        assertEquals("sh run.sh", script.lines()[1])
    }

    @Test
    fun `the conditional hand-back runs only for a directory that exists and names the app's owner`() {
        val lines = ChrootLaunch.handBackIfPresent("/f/plugin-data", "/f").lines()
        assertEquals("if [ -d '/f/plugin-data' ]; then", lines[0])
        assertTrue(lines[1].startsWith("chown -hR \"\$(stat -c %u:%g '/f')\""))
        assertTrue(lines[2].startsWith("chcon -hR "))
        assertEquals("fi", lines[3])
    }
}
