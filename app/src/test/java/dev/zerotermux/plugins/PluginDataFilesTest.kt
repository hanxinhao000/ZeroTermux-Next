package dev.zerotermux.plugins

import dev.zerotermux.plugins.data.PluginDataFiles
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PluginDataFilesTest {

    // region color schemes

    @Test
    fun colorSchemeParsesColorsAndAnsi() {
        val colors = PluginDataFiles.parseColorScheme(
            """{"foreground":"#E4E4EA","background":"#1B1B22","cursor":"#7AA2F7",
               "ansi":["#000000","#FF0000","#00FF00","#FFFF00","#0000FF","#FF00FF","#00FFFF","#FFFFFF",
                      "#555555","#FF5555","#55FF55","#FFFF55","#5555FF","#FF55FF","#55FFFF","#EEEEEE"]}""",
        )
        assertNotNull(colors)
        assertEquals(0xFFE4E4EA.toInt(), colors!!.foreground)
        assertEquals(0xFF1B1B22.toInt(), colors.background)
        assertEquals(0xFF7AA2F7.toInt(), colors.cursor)
        assertEquals(16, colors.ansi.size)
        assertEquals(0xFFFF0000.toInt(), colors.ansi[1])
        assertEquals(0xFFEEEEEE.toInt(), colors.ansi[15])
    }

    @Test
    fun colorSchemeAcceptsAlphaAndMissingCursor() {
        val ansi = JSONArray((0 until 16).map { "#102030" })
        val colors = PluginDataFiles.parseColorScheme(
            JSONObject()
                .put("foreground", "#80112233")
                .put("background", "#AARRGGBB".let { "#10203040" })
                .put("ansi", ansi)
                .toString(),
        )
        assertNotNull(colors)
        assertEquals(0x80112233.toInt(), colors!!.foreground)
        assertNull(colors.cursor)
    }

    @Test
    fun colorSchemeRejectsBadFiles() {
        val goodAnsi = JSONArray((0 until 16).map { "#000000" })
        fun scheme(foreground: Any?, background: Any? = "#000000", ansi: Any? = goodAnsi): String =
            JSONObject()
                .put("foreground", foreground ?: JSONObject.NULL)
                .put("background", background)
                .put("ansi", ansi ?: JSONObject.NULL)
                .toString()

        assertNull(PluginDataFiles.parseColorScheme("not json"))
        assertNull(PluginDataFiles.parseColorScheme("[1,2]"))
        assertNull(PluginDataFiles.parseColorScheme(scheme(null)))
        assertNull(PluginDataFiles.parseColorScheme(scheme("#ZZZ")))
        assertNull(PluginDataFiles.parseColorScheme(scheme("#12345")))
        assertNull(PluginDataFiles.parseColorScheme(scheme("#000000", ansi = JSONArray((0 until 15).map { "#000000" }))))
        assertNull(PluginDataFiles.parseColorScheme(scheme("#000000", ansi = "#000000")))
        // A malformed cursor fails the file rather than silently dropping it.
        assertNull(
            PluginDataFiles.parseColorScheme(
                JSONObject()
                    .put("foreground", "#000000")
                    .put("background", "#000000")
                    .put("cursor", "red")
                    .put("ansi", goodAnsi)
                    .toString(),
            ),
        )
        // Content after the JSON value is not a data file.
        assertNull(
            PluginDataFiles.parseColorScheme(
                JSONObject()
                    .put("foreground", "#000000")
                    .put("background", "#000000")
                    .put("ansi", goodAnsi)
                    .toString() + " trailing",
            ),
        )
    }

    // endregion

    // region extra-keys layouts

    @Test
    fun keyLayoutParsesRowsObjectAndBareArray() {
        val fromObject = PluginDataFiles.parseKeyLayout(
            """{"rows":[["ESC","TAB","CTRL","ALT"],["/","-"]]}""",
        )
        assertEquals(listOf(listOf("ESC", "TAB", "CTRL", "ALT"), listOf("/", "-")), fromObject)

        val fromArray = PluginDataFiles.parseKeyLayout("""[["HOME","END"],["PGUP"]]""")
        assertEquals(listOf(listOf("HOME", "END"), listOf("PGUP")), fromArray)
    }

    @Test
    fun keyLayoutTrimsKeysAndSkipsEmptyRows() {
        val rows = PluginDataFiles.parseKeyLayout("""{"rows":[[],["  ESC  "],[]]}""")
        assertEquals(listOf(listOf("ESC")), rows)
    }

    @Test
    fun keyLayoutRejectsBadFiles() {
        assertNull(PluginDataFiles.parseKeyLayout("not json"))
        assertNull(PluginDataFiles.parseKeyLayout("""{"rows":"ESC"}"""))
        assertNull(PluginDataFiles.parseKeyLayout("""{"rows":["ESC"]}"""))
        assertNull(PluginDataFiles.parseKeyLayout("""{"rows":[[" "]]}"""))
        assertNull(PluginDataFiles.parseKeyLayout("""{"rows":[["a\nb"]]}"""))
        assertNull(PluginDataFiles.parseKeyLayout("""{"rows":[[]]}"""))
        // More than five rows is refused.
        val manyRows = (0 until 6).joinToString(",", "[", "]") { "[\"k$it\"]" }
        assertNull(PluginDataFiles.parseKeyLayout("""{"rows":$manyRows}"""))
        // More than fourteen keys in one row is refused.
        val wideRow = (0 until 15).joinToString(",", "[", "]") { "\"k$it\"" }
        assertNull(PluginDataFiles.parseKeyLayout("""{"rows":[$wideRow]}"""))
        // Termux's {key, popup} objects are not keys: the file is refused rather than
        // showing the object's JSON text as the label.
        assertNull(
            PluginDataFiles.parseKeyLayout(
                """{"rows":[[{"key":"CTRL","popup":["a","b"]},"ESC"]]}""",
            ),
        )
        assertNull(PluginDataFiles.parseKeyLayout("""{"rows":[[5,"ESC"]]}"""))
    }

    // endregion

    // region panel schemas

    private fun schema(block: JSONObject.() -> Unit = {}): String {
        val doc = JSONObject()
            .put("kind", "form")
            .put(
                "fields",
                JSONArray()
                    .put(
                        JSONObject()
                            .put("key", "mirror")
                            .put("label", JSONObject().put("en", "Mirror").put("zh", "镜像"))
                            .put("type", "text"),
                    )
                    .put(
                        JSONObject()
                            .put("key", "auto")
                            .put("label", JSONObject().put("en", "Automatic"))
                            .put("type", "toggle"),
                    )
                    .put(
                        JSONObject()
                            .put("key", "region")
                            .put("label", JSONObject().put("en", "Region"))
                            .put("type", "choice")
                            .put(
                                "options",
                                JSONArray()
                                    .put(JSONObject().put("value", "cn").put("label", JSONObject().put("en", "China")))
                                    .put(JSONObject().put("value", "global").put("label", JSONObject().put("en", "Global"))),
                            ),
                    ),
            )
        doc.block()
        return doc.toString()
    }

    @Test
    fun panelSchemaParsesForm() {
        val parsed = PluginDataFiles.parsePanelSchema(
            schema {
                put("submit", JSONObject().put("en", "Apply").put("zh", "应用"))
            },
        )
        assertNotNull(parsed)
        assertEquals(PanelKind.Form, parsed!!.kind)
        assertEquals(3, parsed.fields.size)
        assertEquals(PanelFieldType.Text, parsed.fields[0].type)
        assertEquals("mirror", parsed.fields[0].key)
        assertEquals("镜像", parsed.fields[0].label.texts["zh"])
        assertEquals(PanelFieldType.Toggle, parsed.fields[1].type)
        assertEquals(PanelFieldType.Choice, parsed.fields[2].type)
        assertEquals(listOf("cn", "global"), parsed.fields[2].options.map { it.value })
        assertEquals("Apply", parsed.submitLabel?.texts?.get("en"))
        assertEquals("应用", parsed.submitLabel?.texts?.get("zh"))
    }

    @Test
    fun panelSchemaParsesConfirmOnFormAndList() {
        val form = PluginDataFiles.parsePanelSchema(
            schema {
                put("confirm", JSONObject().put("en", "Apply to {title}?").put("zh", "应用到 {title}？"))
            },
        )
        assertNotNull(form)
        assertEquals("Apply to {title}?", form!!.confirm?.texts?.get("en"))
        assertEquals("应用到 {title}？", form.confirm?.texts?.get("zh"))
        assertEquals(
            LocalizedText(mapOf("en" to "Apply to TUNA?", "zh" to "应用到 TUNA？")),
            form.confirmFor("TUNA"),
        )
        // A form has no tapped item, so the placeholder stays literal.
        assertEquals(
            LocalizedText(mapOf("en" to "Apply to {title}?", "zh" to "应用到 {title}？")),
            form.confirmFor(null),
        )

        val list = PluginDataFiles.parsePanelSchema(
            """{"kind":"list","confirm":{"en":"Switch to {title}?"}}""",
        )
        assertNotNull(list)
        assertEquals(LocalizedText(mapOf("en" to "Switch to Aliyun?")), list!!.confirmFor("Aliyun"))

        // confirm is a text object like submit: without English it reads as absent.
        assertNull(
            PluginDataFiles.parsePanelSchema(
                """{"kind":"list","confirm":{"zh":"确定"}}""",
            )!!.confirm,
        )
    }

    @Test
    fun panelSchemaWithOptionsMergesLoadResponse() {
        val parsed = PluginDataFiles.parsePanelSchema(schema {
            // Drop the static options so only the response can supply them.
            getJSONArray("fields").getJSONObject(2).remove("options")
        })!!
        val merged = panelSchemaWithOptions(
            parsed,
            mapOf(
                "region" to listOf(
                    mapOf("value" to "us", "label" to "United States"),
                    mapOf("value" to "eu", "label" to "Europe"),
                ),
                "mirror" to listOf(mapOf("value" to "ignored")),
            ),
        )
        assertNotNull(merged)
        val region = merged!!.fields[2]
        assertEquals(listOf("us", "eu"), region.options.map { it.value })
        assertEquals("United States", region.options[0].label.texts["en"])
        assertNull(region.options[0].label.texts["zh"])
        // A response entry for a non-choice field is ignored.
        assertEquals(PanelFieldType.Text, merged.fields[0].type)
        assertTrue(merged.fields[0].options.isEmpty())
    }

    @Test
    fun panelSchemaWithOptionsReplacesStaticOptions() {
        val parsed = PluginDataFiles.parsePanelSchema(schema())!!
        val merged = panelSchemaWithOptions(
            parsed,
            mapOf("region" to listOf(mapOf("value" to "dynamic", "label" to "Dynamic"))),
        )!!
        assertEquals(listOf("dynamic"), merged.fields[2].options.map { it.value })
    }

    @Test
    fun panelSchemaWithOptionsFailsWhenAChoiceHasNone() {
        val parsed = PluginDataFiles.parsePanelSchema(schema {
            getJSONArray("fields").getJSONObject(2).remove("options")
        })!!
        // Neither the schema nor the response names options for "region".
        assertNull(panelSchemaWithOptions(parsed, null))
        assertNull(panelSchemaWithOptions(parsed, emptyMap()))
        // An entry that parses to zero usable options does not count.
        assertNull(
            panelSchemaWithOptions(
                parsed,
                mapOf("region" to listOf(mapOf("value" to "x"))),
            ),
        )
    }

    @Test
    fun panelResponseOptionsSkipsMalformedEntries() {
        val parsed = panelResponseOptions(
            mapOf(
                "a" to listOf(
                    mapOf("value" to "ok", "label" to "Fine"),
                    mapOf("value" to "", "label" to "blank value"),
                    mapOf("value" to "nolabel"),
                    "not a map",
                    mapOf("value" to "textobject", "label" to mapOf("en" to "nested")),
                ),
                "b" to "not a list",
                "c" to listOf(mapOf("value" to "v", "label" to "L")),
            ),
        )
        assertEquals(setOf("a", "c"), parsed.keys)
        assertEquals(listOf("ok"), parsed["a"]!!.map { it.value })
        assertEquals(1, parsed["c"]!!.size)
        assertTrue(panelResponseOptions(null).isEmpty())
    }

    @Test
    fun panelSchemaParsesListWithoutFields() {
        val parsed = PluginDataFiles.parsePanelSchema("""{"kind":"list"}""")
        assertNotNull(parsed)
        assertEquals(PanelKind.List, parsed!!.kind)
        assertTrue(parsed.fields.isEmpty())
        assertNull(parsed.submitLabel)
    }

    @Test
    fun panelSchemaRejectsBadFiles() {
        assertNull(PluginDataFiles.parsePanelSchema("not json"))
        assertNull(PluginDataFiles.parsePanelSchema("""{"fields":[]}"""))
        assertNull(PluginDataFiles.parsePanelSchema("""{"kind":"grid"}"""))
        // A form needs at least one field.
        assertNull(PluginDataFiles.parsePanelSchema("""{"kind":"form","fields":[]}"""))
        // A choice field may omit options; panel.load then supplies them.
        val dynamic = PluginDataFiles.parsePanelSchema(
            """{"kind":"form","fields":[{"key":"r","label":{"en":"R"},"type":"choice"}]}""",
        )
        assertNotNull(dynamic)
        assertTrue(dynamic!!.fields[0].options.isEmpty())
        // Field keys are restricted.
        assertNull(
            PluginDataFiles.parsePanelSchema(
                """{"kind":"form","fields":[{"key":"a b","label":{"en":"A"}}]}""",
            ),
        )
        // A field needs a label with English text.
        assertNull(
            PluginDataFiles.parsePanelSchema(
                """{"kind":"form","fields":[{"key":"a","label":{"zh":"A"}}]}""",
            ),
        )
    }

    @Test
    fun panelItemsReadsTitleSubtitleAndId() {
        val items = panelItems(
            listOf(
                mapOf("id" to "a", "title" to "First", "subtitle" to "one"),
                mapOf("name" to "Second", "summary" to "two"),
                mapOf("id" to "c"),
                "not a map",
                42,
            ),
        )
        // An id alone is a usable title; entries that are not maps are skipped.
        assertEquals(3, items.size)
        assertEquals(PanelItem("a", "First", "one"), items[0])
        assertEquals(PanelItem("1", "Second", "two"), items[1])
        assertEquals(PanelItem("c", "c", null), items[2])
        assertTrue(panelItems(null).isEmpty())
    }

    @Test
    fun panelItemsMarksAtMostOneSelected() {
        val items = panelItems(
            listOf(
                mapOf("id" to "a", "title" to "First"),
                mapOf("id" to "b", "title" to "Second", "selected" to true),
                mapOf("id" to "c", "title" to "Third", "selected" to true),
                mapOf("id" to "d", "title" to "Fourth", "selected" to "yes"),
            ),
        )
        // Only the first flagged item is selected; later flags and non-boolean ones are not.
        assertEquals(listOf(false, true, false, false), items.map { it.selected })
    }

    // endregion

    // region field values

    @Test
    fun panelFieldValueCoercesToFieldType() {
        val text = PanelField("t", LocalizedText(mapOf("en" to "T")), PanelFieldType.Text, emptyList())
        val toggle = PanelField("o", LocalizedText(mapOf("en" to "O")), PanelFieldType.Toggle, emptyList())
        val choice = PanelField(
            "c", LocalizedText(mapOf("en" to "C")), PanelFieldType.Choice,
            listOf(PanelOption("x", LocalizedText(mapOf("en" to "X")))),
        )
        val values = mapOf<String, Any?>("t" to 42, "o" to "true", "c" to "x")
        assertEquals("42", panelFieldValue(text, values))
        assertEquals(true, panelFieldValue(toggle, values))
        assertEquals("x", panelFieldValue(choice, values))
        // A choice value outside the declared options is not a value the field can hold.
        assertNull(panelFieldValue(choice, mapOf("c" to "y")))
        assertNull(panelFieldValue(toggle, emptyMap()))
        assertEquals(true, panelFieldValue(toggle, mapOf("o" to 1)))
        assertEquals(false, panelFieldValue(toggle, mapOf("o" to 0)))
    }

    // endregion
}
