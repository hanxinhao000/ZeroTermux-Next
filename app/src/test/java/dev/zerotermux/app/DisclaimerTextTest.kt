package dev.zerotermux.app

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DisclaimerTextTest {

    @Test
    fun parsesTheMarkdownTheDisclaimerUses() {
        val blocks = parseDisclaimer(
            """
            # Title

            **Version: 1.0**

            # Chapter 1

            ## Article 1

            Some text.

            * first;
            * second.

            ---
            """.trimIndent()
        )
        assertEquals(
            listOf(
                DisclaimerBlock.Emphasis("Version: 1.0"),
                DisclaimerBlock.Chapter("Chapter 1"),
                DisclaimerBlock.Article("Article 1"),
                DisclaimerBlock.Paragraph("Some text."),
                DisclaimerBlock.Bullet("first;"),
                DisclaimerBlock.Bullet("second."),
                DisclaimerBlock.Rule,
            ),
            blocks,
        )
    }

    @Test
    fun bothLanguageVersionsHaveTheSameStructure() {
        fun shape(name: String) = parseDisclaimer(File("../$name").readText()).map { it::class }
        val chinese = shape("DISCLAIMER.md")
        assertTrue(chinese.count { it == DisclaimerBlock.Article::class } >= 34)
        assertEquals(
            chinese.filter { it != DisclaimerBlock.Paragraph::class },
            shape("DISCLAIMER.en.md").filter { it != DisclaimerBlock.Paragraph::class },
        )
    }
}
