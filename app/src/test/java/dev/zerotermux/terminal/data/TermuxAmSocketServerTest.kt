package dev.zerotermux.terminal.data

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Test

class TermuxAmSocketServerTest {

    @Test
    fun resultIsExitCodeStdoutAndStderrEachEndedByNul() {
        val bytes = encodeAmResult(AmResult(0, "Starting: Intent {}\n", "warn\n"))
        assertEquals("0\u0000Starting: Intent {}\n\u0000warn\n\u0000", String(bytes, Charsets.UTF_8))
    }

    @Test
    fun failureResultKeepsTheExitCodeAndEmptyStdout() {
        val bytes = encodeAmResult(AmResult(1, "", "Error: Unknown command: x\n"))
        assertEquals("1\u0000\u0000Error: Unknown command: x\n\u0000", String(bytes, Charsets.UTF_8))
    }

    @Test
    fun socketLivesInTheEnvironmentDirectoryUnderTheOfficialPackageName() {
        val file = amSocketFile(File("/data/app/files"), 7)
        assertEquals("/data/app/files/environments/7/files/apps/com.termux/termux-am/am.sock", file.path.replace('\\', '/'))
    }

    @Test
    fun describedIntentReadsLikeTheAmTool() {
        val command = AmCommand(
            verb = AmVerb.START,
            action = "android.intent.action.VIEW",
            data = "https://example.com",
            mimeType = null,
            categories = listOf("android.intent.category.BROWSABLE"),
            component = null,
            packageName = null,
            extras = emptyList(),
            flags = 0x10000000,
        )
        assertEquals(
            "Intent { act=android.intent.action.VIEW dat=https://example.com cat=[android.intent.category.BROWSABLE] flg=0x10000000 }",
            describeAmIntent(command),
        )
    }
}
