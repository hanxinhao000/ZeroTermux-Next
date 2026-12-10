package dev.zerotermux.app

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Test

class ShortcutEntryPointTest {
    // The JVM test runtime has no Android activity lifecycle. Check that the exported
    // entry point cannot use the shortcut parsers; the handoff itself is tested separately.
    private val mainActivity = File("src/main/java/dev/zerotermux/MainActivity.kt").readText()

    @Test
    fun exportedActivityDoesNotParseRepairAction() {
        assertFalse(
            "MainActivity must not derive repair mode from the incoming action",
            Regex("""ShortcutAction\s*\.\s*from\s*\(|\bintent\s*\.\s*(?:getAction\s*\(|action\b)""")
                .containsMatchIn(mainActivity),
        )
    }

    @Test
    fun exportedActivityDoesNotParseShortcutPayload() {
        assertFalse(
            "MainActivity must receive shortcut requests through the process-local handoff",
            Regex("""ShortcutRequest\s*\.\s*from\s*\(|\bEXTRA_FROM_SHORTCUT\b""")
                .containsMatchIn(mainActivity),
        )
    }
}
