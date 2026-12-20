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
        assertEquals("ruri /x 'a b'", lines[0])
        assertEquals("s=\$?", lines[1])
        assertTrue(lines[2].startsWith("chown -hR "))
        assertTrue("/data/plugin data/it'\\''s" in lines[2])
        assertTrue(lines[3].startsWith("chcon -hR "))
        assertEquals("exit \$s", lines.last())
    }

    @Test
    fun `a script without exec is wrapped the same way`() {
        val script = ChrootLaunch.handBackAfter("sh run.sh\n", "/d", "/a")
        assertEquals("sh run.sh", script.lines().first())
    }
}
