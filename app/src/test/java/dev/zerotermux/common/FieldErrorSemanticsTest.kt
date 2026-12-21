package dev.zerotermux.common

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Material announces a field in error as "Invalid input" and never reaches the reason written
 * under it, so every field that can be in error with a reason on screen passes that reason on.
 */
class FieldErrorSemanticsTest {
    /** Fields that go into error without any reason on screen, so there is nothing more to say. */
    private val withoutReason = setOf("settings/ui/ColorPickerDialog.kt", "ssh/ui/SshHosts.kt")

    @Test
    fun everyFieldInErrorWithAReasonPassesItToTheReader() {
        val root = File("src/main/java/dev/zerotermux")
        assertTrue("${root.absolutePath} is missing", root.isDirectory)
        val missing = root.walkTopDown()
            .filter { it.extension == "kt" }
            .filter { file -> file.readText().contains(Regex("""\bisError\s*=\s*[^\n]*[a-zA-Z!]""")) }
            .filter { file -> file.relativeTo(root).invariantSeparatorsPath !in withoutReason }
            .filter { file -> file.readText().contains("supportingText") }
            .filter { file ->
                val text = file.readText()
                val fields = Regex("""\bisError\s*=""").findAll(text).count()
                val passed = Regex("""\.fieldError\(|\bfieldError\(""").findAll(text).count()
                passed < fields
            }
            .map { it.relativeTo(root).invariantSeparatorsPath }
            .toList()
        assertTrue("These files have a field in error that reads as \"Invalid input\": $missing", missing.isEmpty())
    }

    @Test
    fun theBlankThatHoldsTheSupportingLineIsHiddenFromReaders() {
        val text = File("src/main/java/dev/zerotermux/common/CommonUi.kt").readText()
        assertTrue(text.contains("""Text(" ", Modifier.clearAndSetSemantics {})"""))
    }
}
