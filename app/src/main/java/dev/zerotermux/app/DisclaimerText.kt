package dev.zerotermux.app

/**
 * One block of the terms of use and disclaimer. The app shows the repository's own
 * DISCLAIMER.md and DISCLAIMER.en.md, so only the Markdown those files use is understood.
 */
internal sealed interface DisclaimerBlock {
    data class Chapter(val text: String) : DisclaimerBlock
    data class Article(val text: String) : DisclaimerBlock
    /** A whole line in bold: the version and dates under the title, and the closing signature. */
    data class Emphasis(val text: String) : DisclaimerBlock
    data class Bullet(val text: String) : DisclaimerBlock
    data class Paragraph(val text: String) : DisclaimerBlock
    data object Rule : DisclaimerBlock
}

/** Asset path of the disclaimer Gradle copies from the repository root at build time. */
internal fun disclaimerAsset(language: String?): String =
    if (language == "zh") "disclaimer/DISCLAIMER.md" else "disclaimer/DISCLAIMER.en.md"

/**
 * Splits the disclaimer into blocks. The document's own title is left out because the reader's
 * top bar already shows it.
 */
internal fun parseDisclaimer(markdown: String): List<DisclaimerBlock> {
    var titleSeen = false
    return markdown.lineSequence().map(String::trim).filter(String::isNotEmpty).mapNotNull { line ->
        when {
            line.startsWith("## ") -> DisclaimerBlock.Article(line.removePrefix("## "))
            line.startsWith("# ") -> if (titleSeen) {
                DisclaimerBlock.Chapter(line.removePrefix("# "))
            } else {
                titleSeen = true
                null
            }
            line == "---" -> DisclaimerBlock.Rule
            line.startsWith("* ") -> DisclaimerBlock.Bullet(line.removePrefix("* "))
            line.length > 4 && line.startsWith("**") && line.endsWith("**") ->
                DisclaimerBlock.Emphasis(line.removeSurrounding("**"))
            else -> DisclaimerBlock.Paragraph(line)
        }
    }.toList()
}
