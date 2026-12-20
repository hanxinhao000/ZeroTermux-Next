package dev.zerotermux.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ZtRootProtocolTest {

    @Test
    fun parsesTheFixedErrorLine() {
        val error = ZtRootError.parseLine(
            "ztroot-error cmd=rm-tree step=unlink errno=EBUSY subject=/data/a b/c message=Device or resource busy",
        )!!
        assertEquals("rm-tree", error.command)
        assertEquals("unlink", error.step)
        assertEquals("EBUSY", error.errno)
        assertEquals("/data/a b/c", error.subject)
        assertEquals("Device or resource busy", error.message)
        assertFalse(error.mountsRemain)
    }

    @Test
    fun aSubjectMayContainTheWordMessage() {
        val error = ZtRootError.parseLine(
            "ztroot-error cmd=ls step=open errno=ENOENT subject=/x message=y message=No such file or directory",
        )!!
        assertEquals("/x message=y", error.subject)
        assertEquals("No such file or directory", error.message)
    }

    @Test
    fun theMountGuardFailureIsRecognized() {
        val error = ZtRootError.parse(
            "PROGRESS 1 2\nztroot-error cmd=guard step=mounts errno=EBUSY subject=/r message=Mounts remain under /r\n",
        )!!
        assertTrue(error.mountsRemain)
    }

    @Test
    fun takesTheLastErrorLineAndIgnoresOtherText() {
        val output = "noise\nztroot-error cmd=a step=s errno=EIO subject=x message=m\n" +
            "ztroot-error cmd=b step=t errno=EPERM subject=y message=n\r\n"
        assertEquals("b", ZtRootError.parse(output)!!.command)
        assertNull(ZtRootError.parse("no failure here"))
        assertNull(ZtRootError.parse(null))
    }

    @Test
    fun rejectsMalformedErrorLines() {
        assertNull(ZtRootError.parseLine("ztroot-error cmd=a step=s errno=EIO subject=x"))
        assertNull(ZtRootError.parseLine("ztroot-error cmd=a step=s subject=x message=m"))
        assertNull(ZtRootError.parseLine("error cmd=a step=s errno=EIO subject=x message=m"))
    }

    @Test
    fun parsesProgressLines() {
        assertEquals(ZtRootProgress(12, 0), ZtRootProgress.parseLine("PROGRESS 12 0"))
        assertEquals(ZtRootProgress(3, 9), ZtRootProgress.parseLine("PROGRESS 3 9\r"))
        assertNull(ZtRootProgress.parseLine("PROGRESS 3"))
        assertNull(ZtRootProgress.parseLine("PROGRESS a b"))
        assertNull(ZtRootProgress.parseLine("progress 1 2"))
    }

    @Test
    fun stripsProgressLinesFromOutput() {
        assertEquals("a\nb", ZtRootProgress.strip("a\nPROGRESS 1 2\nb\nPROGRESS 2 2"))
    }
}
