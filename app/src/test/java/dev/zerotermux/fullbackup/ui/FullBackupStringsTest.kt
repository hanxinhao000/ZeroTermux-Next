package dev.zerotermux.fullbackup.ui

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element

/** The English and Chinese texts of the full data package must cover the same keys with the same arguments. */
class FullBackupStringsTest {
    private val placeholder = Regex("%(\\d+\\$)?[sd]")

    /** Key to the placeholders of its text; a plural's items are joined, each in order. */
    private fun read(dir: String): Map<String, List<String>> {
        val file = File("src/main/res/$dir/strings.xml")
        assertTrue("${file.absolutePath} is missing", file.exists())
        val root = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file).documentElement
        val out = sortedMapOf<String, List<String>>()
        val nodes = root.childNodes
        for (i in 0 until nodes.length) {
            val node = nodes.item(i) as? Element ?: continue
            val name = node.getAttribute("name")
            if (!name.startsWith("full_backup")) continue
            out[name] = when (node.tagName) {
                "string" -> placeholder.findAll(node.textContent).map { it.value }.toList()
                else -> {
                    val items = node.getElementsByTagName("item")
                    (0 until items.length).flatMap { placeholder.findAll(items.item(it).textContent).map { m -> m.value } }
                }
            }
        }
        return out
    }

    @Test
    fun bothLanguagesHaveEveryKey() {
        val en = read("values")
        val zh = read("values-zh")
        assertTrue("no full data package texts found", en.size > 40)
        assertEquals(en.keys, zh.keys)
    }

    @Test
    fun bothLanguagesTakeTheSameArguments() {
        val en = read("values")
        val zh = read("values-zh")
        en.forEach { (key, args) ->
            // Plurals differ in the number of items, so compare the distinct arguments they use.
            assertEquals(key, args.toSet(), zh.getValue(key).toSet())
        }
    }

    @Test
    fun theTextsUseNoExclamationMarkOrDash() {
        listOf("values", "values-zh").forEach { dir ->
            val file = File("src/main/res/$dir/strings.xml").readLines().filter { it.contains("name=\"full_backup") }
            file.forEach { line ->
                val text = line.substringAfter(">", "")
                assertTrue(line, !text.contains('!') && !text.contains('！') && !text.contains('—') && !text.contains(" - "))
            }
        }
    }
}
