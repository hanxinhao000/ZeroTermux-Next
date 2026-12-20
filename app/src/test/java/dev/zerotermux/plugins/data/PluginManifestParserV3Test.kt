package dev.zerotermux.plugins.data

import dev.zerotermux.plugins.InterceptEngine
import dev.zerotermux.plugins.ManifestProblem
import dev.zerotermux.plugins.ManifestProblem.Kind
import dev.zerotermux.plugins.PageRules
import dev.zerotermux.plugins.SCHEMA3_MIN_APP_VERSION
import dev.zerotermux.plugins.PluginCapability
import dev.zerotermux.plugins.PluginManifest
import dev.zerotermux.plugins.Schema3Capability
import dev.zerotermux.plugins.host.HostCapability
import dev.zerotermux.plugins.region.RegionBehavior
import dev.zerotermux.plugins.region.RegionDeclaration
import dev.zerotermux.plugins.region.RegionId
import dev.zerotermux.plugins.region.RegionOrder
import dev.zerotermux.plugins.region.RegionSource
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PluginManifestParserV3Test {

    private val appVersion = 6

    /** The spec's complete example (1.10), trimmed to what the unit test needs. */
    private fun base(): JSONObject = JSONObject(
        """
        {
          "schema": 3, "id": "dev.example.workspace", "version": "2.0.0", "minAppVersion": 6,
          "name": {"en": "Workspace"}, "summary": {"en": "S"}, "description": {"en": "D"},
          "developer": "Example", "license": "Apache-2.0", "source": "https://github.com/example/workspace",
          "environments": ["debian", "ubuntu"],
          "capabilities": ["notify", "read-sessions", "storage"],
          "settings": "dashboard",
          "intercepts": [
            {"region": "session.open@1", "may": ["observe", "modify-args"], "order": "normal"},
            {"region": "environment.start@1", "may": ["observe"], "script": "hooks/start.sh", "phases": ["after"]},
            {"region": "terminal.status@1", "may": ["modify-result"]},
            {"region": "settings.entries@1", "may": ["modify-result"]},
            {"region": "terminal.layout@1", "may": ["modify-result"], "experimental": true}
          ],
          "contributes": {
            "program": {"script": "bin/main.sh", "activation": ["environment.started", "region:session.open@1"]},
            "pages": [{"id": "dashboard", "title": {"en": "Dashboard"}, "file": "pages/dashboard.json", "program": true}],
            "terminalActions": [{"id": "sync", "title": {"en": "Sync now"}, "program": true}],
            "settingsEntries": [{"id": "auto", "title": {"en": "Auto"}, "kind": "toggle", "program": true}],
            "terminalLayouts": [{"id": "wide", "name": {"en": "Wide"}, "file": "layouts/wide.json"}]
          }
        }
        """.trimIndent(),
    )

    private fun parse(doc: JSONObject) = parsePluginManifestV3(doc.toString(), appVersion)

    private fun failure(doc: JSONObject): List<ManifestProblem> {
        val result = parse(doc)
        assertTrue("expected a failure, got $result", result is ManifestResult.Failure)
        return (result as ManifestResult.Failure).problems
    }

    private fun problems(edit: (JSONObject) -> Unit): List<ManifestProblem> {
        val doc = base()
        edit(doc)
        return failure(doc)
    }

    private fun assertProblem(kind: Kind, path: String, edit: (JSONObject) -> Unit) {
        val found = problems(edit)
        assertTrue("expected $kind at $path in $found", ManifestProblem(kind, path) in found)
    }

    private fun JSONObject.contributes(): JSONObject = getJSONObject("contributes")

    private fun JSONObject.intercept(i: Int): JSONObject = getJSONArray("intercepts").getJSONObject(i)

    private fun success(doc: JSONObject): PluginManifest {
        val result = parse(doc)
        assertTrue("expected success, got $result", result is ManifestResult.Success)
        return (result as ManifestResult.Success).manifest
    }

    // --- valid ---

    @Test
    fun validManifestProducesTheSharedModel() {
        val m = success(base())
        assertEquals(3, m.schema)
        assertEquals(setOf(Schema3Capability.ReadSessions, Schema3Capability.Storage), m.schema3Capabilities)
        assertEquals(5, m.intercepts.size)
        assertEquals(RegionId("environment.start", 1), m.intercepts[1].region)
        assertEquals("hooks/start.sh", m.intercepts[1].script)
        assertTrue(m.contributions.pages.single().program)
        assertEquals("", m.contributions.pages.single().script)
        val action = m.contributions.terminalActions.single()
        assertTrue(action.program)
        assertNull(action.script)
        assertTrue(m.contributions.settingsEntries.single().program)
        assertEquals("bin/main.sh", m.contributions.program?.script)
        assertEquals(listOf("environment.started", "region:session.open@1"), m.contributions.program?.activation)
        assertEquals("wide", m.contributions.terminalLayouts.single().id)
        assertEquals(setOf(RegionBehavior.Observe, RegionBehavior.ModifyArgs), m.intercepts[0].may)
    }

    @Test
    fun schema3CapabilitiesStayOutOfTheSchema2Sets() {
        val doc = base()
        doc.put("capabilities", JSONArray(listOf("network", "storage", "vibrate", "modify-environment")))
        val m = success(doc)
        assertEquals(setOf(PluginCapability.Network), m.capabilities)
        assertEquals(setOf(HostCapability.Vibrate), m.hostCapabilities)
        assertTrue(m.modifyEnvironment)
        assertEquals(setOf(Schema3Capability.Storage), m.schema3Capabilities)
    }

    @Test
    fun exportsKeepProgramAndSchemas() {
        val doc = base()
        doc.put(
            "exports",
            JSONArray(
                """[{"id":"sum","program":true,"description":{"en":"Adds"},
                    "inputSchema":{"type":"object"},"outputSchema":{"type":"number"}},
                   {"id":"old","script":"bin/old.sh"}]""",
            ),
        )
        val m = success(doc)
        assertTrue(m.exports[0].program)
        assertEquals("", m.exports[0].script)
        assertEquals("Adds", m.exports[0].description?.resolve("en"))
        assertNotNull(m.exports[0].inputSchema)
        assertFalse(m.exports[1].program)
        assertEquals("bin/old.sh", m.exports[1].script)
    }

    @Test
    fun terminalKeysParse() {
        val doc = base()
        doc.put(
            "intercepts",
            JSONArray(
                listOf("terminal.gesture", "terminal.keyboard", "terminal.toolbar", "terminal.decorations").map {
                    JSONObject("""{"region":"$it@1","may":["modify-result"],"experimental":true}""")
                },
            ),
        )
        doc.remove("settings")
        val c = doc.contributes()
        c.getJSONObject("program").put("activation", JSONArray(listOf("environment.started")))
        c.remove("settingsEntries")
        c.remove("terminalLayouts")
        c.put(
            "terminalGestures",
            JSONObject(
                """{"bindings":[{"gesture":"double-tap","action":{"kind":"host-command","command":"toggle-keyboard"}},
                    {"gesture":"swipe-left","action":null}],"selection":{"wordCharacters":"-_./~"}}""",
            ),
        )
        c.put(
            "terminalKeyboard",
            JSONObject("""{"showOnOpen":true,"keys":[{"key":"ctrl+c","action":{"kind":"send-text","text":"x"}}]}"""),
        )
        c.put(
            "terminalToolbar",
            JSONObject(
                """{"remove":["paste"],"move":[{"id":"menu","after":null}],
                    "add":[{"id":"sync","label":{"en":"Sync"},"icon":"cloud-upload",
                            "action":{"kind":"run-action","target":"sync"},"after":"ai"}]}""",
            ),
        )
        c.put(
            "terminalDecorations",
            JSONArray(
                """[{"id":"err","match":"pattern","pattern":"ERROR.*","style":"highlight",
                    "action":{"kind":"open-page","target":"dashboard"}}]""",
            ),
        )
        val m = success(doc).contributions
        assertEquals(2, m.terminalGestures?.bindings?.size)
        assertNull(m.terminalGestures?.bindings?.get(1)?.action)
        assertEquals("ctrl+c", m.terminalKeyboard?.keys?.single()?.key)
        assertEquals(1, m.terminalToolbar?.add?.size)
        assertEquals("err", m.terminalDecorations.single().id)
    }

    @Test
    fun dispatcherRoutesBySchemaOnly() {
        assertTrue(readPluginManifest(base().toString(), appVersion) is ManifestResult.Success)
        val higher = base().put("schema", 4).toString()
        assertTrue(readPluginManifest(higher, appVersion) is ManifestResult.NewerAppRequired)
        // A schema 2 document naming schema 3 keys is still read by the schema 2 rules.
        val two = JSONObject(
            """{"schema":2,"id":"dev.example.old","version":"1.0.0","minAppVersion":1,"name":{"en":"N"},
               "summary":{"en":"S"},"description":{"en":"D"},"developer":"E","license":"MIT",
               "source":"https://example.com/x","intercepts":[{"bogus":1}],"contributes":{"program":{}}}""",
        )
        val result = readPluginManifest(two.toString(), 1)
        assertTrue(result is ManifestResult.Success)
        assertEquals(2, (result as ManifestResult.Success).manifest.schema)
    }

    @Test
    fun nonIntegerSchemaReadsAsSchema2AndFailsTheSameWay() {
        // 3.0 and 3.5 are not schema 3: the schema 2 parser reports the wrong type, as it does for any non-integer.
        for (literal in listOf("3.0", "3.5")) {
            val json = base().toString().replace(Regex("\"schema\":3(?![0-9.])"), "\"schema\":$literal")
            val result = readPluginManifest(json, appVersion)
            assertTrue("expected a failure for $literal, got $result", result is ManifestResult.Failure)
            val problems = (result as ManifestResult.Failure).problems
            assertEquals(
                (parsePluginManifest(json, appVersion) as ManifestResult.Failure).problems,
                problems,
            )
            assertTrue(ManifestProblem(Kind.WrongType, "schema") in problems)
        }
    }

    @Test
    fun schema2NamingSchema3CapabilityStillFails() {
        val two = JSONObject(
            """{"schema":2,"id":"dev.example.old","version":"1.0.0","minAppVersion":1,"name":{"en":"N"},
               "summary":{"en":"S"},"description":{"en":"D"},"developer":"E","license":"MIT",
               "source":"https://example.com/x","capabilities":["storage"]}""",
        )
        val result = readPluginManifest(two.toString(), 1)
        assertTrue(result is ManifestResult.Failure)
        assertTrue(ManifestProblem(Kind.UnknownValue, "capabilities[0]") in (result as ManifestResult.Failure).problems)
    }

    // --- version gate ---

    @Test
    fun newerMinAppVersionIsNotAFailure() {
        assertEquals(ManifestResult.NewerAppRequired(99), parse(base().put("minAppVersion", 99)))
    }

    @Test
    fun minAppVersionBelowSchema3Floor() =
        assertProblem(Kind.MinAppVersionTooLow, "minAppVersion") { it.put("minAppVersion", 5) }

    @Test
    fun minAppVersionAtSchema3FloorIsAccepted() {
        val result = parse(base().put("minAppVersion", SCHEMA3_MIN_APP_VERSION))
        assertTrue(result is ManifestResult.Success)
    }

    // --- unknown keys, replaced keys ---

    @Test
    fun unknownKeysAtEveryLevel() {
        assertProblem(Kind.UnknownKey, "bogus") { it.put("bogus", 1) }
        assertProblem(Kind.UnknownKey, "contributes.bogus") { it.contributes().put("bogus", 1) }
        assertProblem(Kind.UnknownKey, "contributes.pages[0].colour") {
            it.contributes().getJSONArray("pages").getJSONObject(0).put("colour", "red")
        }
        assertProblem(Kind.UnknownKey, "intercepts[0].extra") { it.intercept(0).put("extra", true) }
        assertProblem(Kind.UnknownKey, "contributes.program.extra") {
            it.contributes().getJSONObject("program").put("extra", 1)
        }
        assertProblem(Kind.UnknownKey, "contributes.settingsEntries[0].extra") {
            it.contributes().getJSONArray("settingsEntries").getJSONObject(0).put("extra", 1)
        }
        assertProblem(Kind.UnknownKey, "exports[0].extra") {
            it.put("exports", JSONArray("""[{"id":"a","program":true,"extra":1}]"""))
        }
    }

    @Test
    fun hooksAreReplaced() = assertProblem(Kind.ReplacedInSchema3, "contributes.hooks") {
        it.contributes().put("hooks", JSONObject("""{"session.opened":"h.sh"}"""))
    }

    // --- handlers ---

    @Test
    fun scriptAndProgramConflict() = assertProblem(Kind.ConflictingHandler, "contributes.pages[0]") {
        it.contributes().getJSONArray("pages").getJSONObject(0).put("script", "bin/page.sh")
    }

    @Test
    fun neitherScriptNorProgramConflicts() = assertProblem(Kind.ConflictingHandler, "contributes.pages[0]") {
        it.contributes().getJSONArray("pages").getJSONObject(0).remove("program")
    }

    @Test
    fun programWithSessionRun() = assertProblem(Kind.ConflictingRun, "contributes.terminalActions[0]") {
        it.contributes().getJSONArray("terminalActions").getJSONObject(0).put("run", "session")
    }

    @Test
    fun programNeedsTheProgramContribution() = assertProblem(Kind.ProgramRequired, "contributes.pages[0]") {
        it.contributes().remove("program")
    }

    @Test
    fun programFlagMustBeBoolean() = assertProblem(Kind.WrongType, "contributes.pages[0].program") {
        it.contributes().getJSONArray("pages").getJSONObject(0).put("program", "yes")
    }

    @Test
    fun programFalseIsTheSameAsAbsent() {
        val doc = base()
        val page = doc.contributes().getJSONArray("pages").getJSONObject(0)
        page.put("program", false).put("script", "bin/page.sh")
        val m = success(doc)
        assertFalse(m.contributions.pages.single().program)
        assertEquals("bin/page.sh", m.contributions.pages.single().script)
    }

    @Test
    fun colorSchemeFileAndProgramConflict() = assertProblem(Kind.ConflictingSource, "contributes.colorSchemes[0]") {
        it.contributes().put(
            "colorSchemes",
            JSONArray("""[{"id":"c","name":{"en":"C"},"file":"c.json","program":true}]"""),
        )
    }

    // --- intercepts ---

    @Test
    fun regionProblems() {
        assertProblem(Kind.UnknownRegion, "intercepts[0]") { it.intercept(0).put("region", "session.nothing@1") }
        assertProblem(Kind.UnsupportedRegionVersion, "intercepts[0]") { it.intercept(0).put("region", "session.open@7") }
        assertProblem(Kind.InvalidId, "intercepts[0].region") { it.intercept(0).put("region", "nonsense") }
        assertProblem(Kind.NoBehaviors, "intercepts[0]") { it.intercept(0).put("may", JSONArray()) }
        assertProblem(Kind.UnknownValue, "intercepts[0].may[0]") { it.intercept(0).put("may", JSONArray(listOf("bogus"))) }
        assertProblem(Kind.DuplicateId, "intercepts[0].may[1]") {
            it.intercept(0).put("may", JSONArray(listOf("observe", "observe")))
        }
        assertProblem(Kind.BehaviorNotOffered, "intercepts[2]") {
            it.intercept(2).put("may", JSONArray(listOf("observe")))
        }
        assertProblem(Kind.ExperimentalNotAccepted, "intercepts[4]") { it.intercept(4).put("experimental", false) }
        assertProblem(Kind.UnknownValue, "intercepts[0].order") { it.intercept(0).put("order", "first") }
    }

    @Test
    fun duplicateRegion() = assertProblem(Kind.DuplicateRegion, "intercepts[1]") {
        it.intercept(1).put("region", "session.open@1")
    }

    @Test
    fun allUnknownBehaviorsDoNotAlsoReportNoBehaviors() {
        val found = problems { it.intercept(0).put("may", JSONArray(listOf("bogus"))) }
        assertFalse(found.any { it.kind == Kind.NoBehaviors })
    }

    @Test
    fun phasesRules() {
        val start = 1
        assertProblem(Kind.InvalidPhases, "intercepts[$start].phases") { it.intercept(start).remove("phases") }
        assertProblem(Kind.InvalidPhases, "intercepts[$start].phases") { it.intercept(start).put("phases", JSONArray()) }
        assertProblem(Kind.InvalidPhases, "intercepts[$start].phases") {
            it.intercept(start).put("phases", JSONArray(listOf("after", "after")))
        }
        assertProblem(Kind.InvalidPhases, "intercepts[0].phases") { it.intercept(0).put("phases", JSONArray(listOf("after"))) }
        // cancel needs the before phase
        assertProblem(Kind.InvalidPhases, "intercepts[$start].phases") {
            it.intercept(start).put("may", JSONArray(listOf("cancel")))
        }
    }

    @Test
    fun notificationRegionsOnlyAfter() {
        val ok = base()
        ok.getJSONArray("intercepts").put(
            JSONObject("""{"region":"session.close@1","may":["observe"],"script":"h.sh","phases":["after"]}"""),
        )
        success(ok)
        assertProblem(Kind.InvalidPhases, "intercepts[5].phases") {
            it.getJSONArray("intercepts").put(
                JSONObject("""{"region":"session.close@1","may":["observe"],"script":"h.sh","phases":["before"]}"""),
            )
        }
    }

    @Test
    fun scriptNotAllowedOnStreamingAndSurface() {
        assertProblem(Kind.ScriptNotAllowed, "intercepts[2].script") { it.intercept(2).put("script", "h.sh") }
        assertProblem(Kind.ScriptNotAllowed, "intercepts[5].script") {
            it.getJSONArray("intercepts").put(
                JSONObject("""{"region":"session.output@1","may":["observe"],"script":"h.sh","phases":["after"]}"""),
            )
        }
    }

    @Test
    fun interceptNeedsAHandler() {
        // A blocking region without script or program.
        assertProblem(Kind.ProgramRequired, "intercepts[0]") { it.contributes().remove("program") }
        // A surface region with neither static data nor a program.
        val noProgram = problems {
            it.contributes().remove("program")
            it.getJSONArray("intercepts").put(JSONObject("""{"region":"terminal.keys@1","may":["modify-result"]}"""))
        }
        assertTrue(ManifestProblem(Kind.NoHandler, "intercepts[5]") in noProgram)
    }

    @Test
    fun staticDataCoversASurfaceIntercept() {
        val doc = base()
        doc.getJSONArray("intercepts").put(JSONObject("""{"region":"terminal.menu@1","may":["modify-result"]}"""))
        success(doc)
    }

    // --- program ---

    private fun activation(vararg words: String): (JSONObject) -> Unit = {
        it.contributes().getJSONObject("program").put("activation", JSONArray(words.toList()))
    }

    @Test
    fun activationRules() {
        assertProblem(Kind.InvalidActivation, "contributes.program.activation[1]", activation("environment.started", "environment.started"))
        assertProblem(Kind.InvalidActivation, "contributes.program.activation[0]", activation("bogus"))
        assertProblem(Kind.InvalidActivation, "contributes.program.activation[0]", activation("region:session.close@1"))
        // a region handled by a script cannot activate the program
        assertProblem(Kind.InvalidActivation, "contributes.program.activation[0]", activation("region:environment.start@1"))
        assertProblem(Kind.InvalidActivation, "contributes.program.activation") {
            it.contributes().getJSONObject("program").put("activation", JSONArray(List(17) { "environment.started" }))
        }
    }

    @Test
    fun programScriptMustBeAPackagePath() = assertProblem(Kind.InvalidPath, "contributes.program.script") {
        it.contributes().getJSONObject("program").put("script", "../x.sh")
    }

    // --- settingsEntries ---

    @Test
    fun settingsEntriesNeedDeclaredRegion() = assertProblem(Kind.RegionNotDeclared, "contributes.settingsEntries") {
        it.intercept(3).put("region", "terminal.menu@1")
    }

    private fun entry(vararg edits: Pair<String, Any?>): (JSONObject) -> Unit = { doc ->
        val e = doc.contributes().getJSONArray("settingsEntries").getJSONObject(0)
        edits.forEach { (k, v) -> if (v == null) e.remove(k) else e.put(k, v) }
    }

    @Test
    fun settingsEntryRules() {
        assertProblem(Kind.UnknownValue, "contributes.settingsEntries[0].kind", entry("kind" to "dial"))
        assertProblem(
            Kind.UnknownPanel,
            "contributes.settingsEntries[0].page",
            entry("kind" to "page", "program" to null, "page" to "nope"),
        )
        assertProblem(Kind.MissingField, "contributes.settingsEntries[0].page", entry("kind" to "page", "program" to null))
        assertProblem(Kind.ConflictingHandler, "contributes.settingsEntries[0]", entry("script" to "x.sh"))
        assertProblem(Kind.ConflictingHandler, "contributes.settingsEntries[0]", entry("program" to null))
        assertProblem(Kind.ConflictingRun, "contributes.settingsEntries[0]", entry("kind" to "action", "run" to "session"))
        assertProblem(Kind.InvalidId, "contributes.settingsEntries[0].id", entry("id" to "Bad Id"))
    }

    // --- secrets ---

    @Test
    fun secretsNeedTheCapability() = assertProblem(Kind.CapabilityRequired, "contributes.secrets") {
        it.contributes().put("secrets", JSONArray("""[{"name":"token","description":{"en":"T"}}]"""))
    }

    @Test
    fun secretsWithTheCapabilityParse() {
        val doc = base()
        doc.put("capabilities", JSONArray(listOf("secrets")))
        doc.contributes().put("secrets", JSONArray("""[{"name":"token","description":{"en":"T"}}]"""))
        assertEquals(1, success(doc).contributions.secrets.size)
    }

    // --- terminal keys ---

    private fun withTerminal(key: String, region: String, value: Any, experimental: Boolean = true): JSONObject {
        val doc = base()
        doc.getJSONArray("intercepts").put(
            JSONObject("""{"region":"$region@1","may":["modify-result"],"experimental":$experimental}"""),
        )
        doc.contributes().put(key, value)
        return doc
    }

    private fun terminalProblems(key: String, region: String, value: Any): List<ManifestProblem> =
        failure(withTerminal(key, region, value))

    @Test
    fun terminalKeyNeedsItsRegionDeclared() {
        val doc = base()
        doc.contributes().put("terminalGestures", JSONObject("""{"bindings":[]}"""))
        assertTrue(ManifestProblem(Kind.RegionNotDeclared, "contributes.terminalGestures") in failure(doc))
    }

    @Test
    fun terminalRegionNeedsExperimentalAcceptance() {
        val doc = withTerminal("terminalGestures", "terminal.gesture", JSONObject("""{"bindings":[]}"""), experimental = false)
        assertTrue(ManifestProblem(Kind.ExperimentalNotAccepted, "intercepts[5]") in failure(doc))
    }

    @Test
    fun gestureRules() {
        fun bad(binding: String, path: String) {
            val found = terminalProblems("terminalGestures", "terminal.gesture", JSONObject("""{"bindings":[$binding]}"""))
            assertTrue("$path in $found", ManifestProblem(Kind.InvalidTerminalRule, path) in found)
        }
        bad("""{"gesture":"shake","action":null}""", "contributes.terminalGestures.bindings[0].gesture")
        bad(
            """{"gesture":"tap","action":{"kind":"host-command","command":"reboot"}}""",
            "contributes.terminalGestures.bindings[0].action.command",
        )
        bad("""{"gesture":"tap","action":{"kind":"fly"}}""", "contributes.terminalGestures.bindings[0].action.kind")
        bad(
            """{"gesture":"tap","action":{"kind":"run-action","target":"missing"}}""",
            "contributes.terminalGestures.bindings[0].action.target",
        )
        val long = JSONObject("""{"selection":{"wordCharacters":"${"x".repeat(33)}"}}""")
        assertTrue(
            ManifestProblem(Kind.InvalidTerminalRule, "contributes.terminalGestures.selection.wordCharacters") in
                terminalProblems("terminalGestures", "terminal.gesture", long),
        )
    }

    @Test
    fun keyboardRules() {
        val found = terminalProblems(
            "terminalKeyboard",
            "terminal.keyboard",
            JSONObject(
                """{"keys":[{"key":"Ctrl+C","action":null},{"key":"ctrl+q","action":null},{"key":"ctrl+q","action":null}]}""",
            ),
        )
        assertTrue(ManifestProblem(Kind.InvalidTerminalRule, "contributes.terminalKeyboard.keys[0].key") in found)
        assertTrue(ManifestProblem(Kind.InvalidTerminalRule, "contributes.terminalKeyboard.keys[2].key") in found)
    }

    @Test
    fun toolbarRules() {
        val tooMany = JSONArray(
            List(9) { """{"id":"a$it","label":{"en":"A"},"action":{"kind":"host-command","command":"paste"}}""" }
                .map(::JSONObject),
        )
        assertTrue(
            ManifestProblem(Kind.InvalidTerminalRule, "contributes.terminalToolbar.add") in
                terminalProblems("terminalToolbar", "terminal.toolbar", JSONObject().put("add", tooMany)),
        )
        val found = terminalProblems(
            "terminalToolbar",
            "terminal.toolbar",
            JSONObject(
                """{"add":[{"id":"x","label":{"en":"X"},"icon":"nope","action":{"kind":"send-text","text":""}}]}""",
            ),
        )
        assertTrue(ManifestProblem(Kind.UnknownValue, "contributes.terminalToolbar.add[0].icon") in found)
        assertTrue(ManifestProblem(Kind.InvalidTerminalRule, "contributes.terminalToolbar.add[0].action.text") in found)
        val noLabel = terminalProblems(
            "terminalToolbar",
            "terminal.toolbar",
            JSONObject("""{"add":[{"id":"x","action":{"kind":"host-command","command":"paste"}}]}"""),
        )
        assertTrue(ManifestProblem(Kind.MissingField, "contributes.terminalToolbar.add[0].label") in noLabel)
    }

    @Test
    fun decorationRules() {
        fun bad(rule: String, path: String) {
            val found = terminalProblems("terminalDecorations", "terminal.decorations", JSONArray("[$rule]"))
            assertTrue("$path in $found", ManifestProblem(Kind.InvalidTerminalRule, path) in found)
        }
        bad("""{"id":"a","match":"pattern","pattern":"(","style":"link"}""", "contributes.terminalDecorations[0].pattern")
        bad("""{"id":"a","match":"prompt","pattern":"x","style":"marker"}""", "contributes.terminalDecorations[0].pattern")
        bad("""{"id":"a","match":"glob","style":"link"}""", "contributes.terminalDecorations[0].match")
        bad("""{"id":"a","match":"osc8-link","style":"sparkle"}""", "contributes.terminalDecorations[0].style")
        val noPattern = terminalProblems(
            "terminalDecorations",
            "terminal.decorations",
            JSONArray("""[{"id":"a","match":"pattern","style":"link"}]"""),
        )
        assertTrue(ManifestProblem(Kind.MissingField, "contributes.terminalDecorations[0].pattern") in noPattern)
    }

    // --- shared rules still apply, with the same paths ---

    @Test
    fun schema2RulesAreInherited() {
        assertProblem(Kind.MissingField, "name") { it.remove("name") }
        assertProblem(Kind.InvalidSource, "source") { it.put("source", "http://x") }
        assertProblem(Kind.UnknownPanel, "settings") { it.put("settings", "nope") }
        assertProblem(Kind.UnknownValue, "capabilities[3]") {
            it.put("capabilities", JSONArray(listOf("notify", "storage", "secrets", "teleport")))
        }
        assertProblem(Kind.NoAction, "contributes.terminalActions[0]") {
            it.contributes().getJSONArray("terminalActions").getJSONObject(0).remove("program")
        }
    }

    @Test
    fun allProblemsAreListedTogether() {
        val found = problems {
            it.put("bogus", 1)
            it.remove("name")
            it.intercept(0).put("region", "session.nothing@1")
        }
        val kinds = found.map { it.kind }.toSet()
        assertTrue(kinds.containsAll(setOf(Kind.UnknownKey, Kind.MissingField, Kind.UnknownRegion)))
    }

    // --- page rules ---

    @Test
    fun pageRulesStartEqual() {
        val page = """{"components":[{"type":"heading","id":"a","text":{"en":"Hi"}}]}"""
        assertTrue(PluginPages.parse(page, emptySet(), PageRules.Schema2) is PluginPages.PageResult.Success)
        assertTrue(PluginPages.parse(page, emptySet(), PageRules.Schema3) is PluginPages.PageResult.Success)
        val unknown = """{"components":[{"type":"gauge","id":"a"}]}"""
        assertTrue(PluginPages.parse(unknown, emptySet(), PageRules.Schema3) is PluginPages.PageResult.Failure)
        assertEquals(PageRules.Schema2, PageRules.forSchema(2))
        assertEquals(PageRules.Schema3, PageRules.forSchema(3))
    }

    // --- declaration merge ---

    @Test
    fun mergeUnionsBehaviorsAndTakesTheDeclaredOrder() {
        val id = RegionId("terminal.menu", 1)
        val translated = RegionDeclaration(
            id, setOf(RegionBehavior.ModifyResult), RegionOrder.Normal,
            RegionSource.Schema2(listOf("contributes.terminalActions")),
        )
        val declared = RegionDeclaration(
            id, setOf(RegionBehavior.Observe), RegionOrder.Early, RegionSource.Schema3, experimental = true,
        )
        val other = RegionDeclaration(
            RegionId("session.open", 1), setOf(RegionBehavior.Observe), RegionOrder.Late, RegionSource.Schema3,
        )
        val merged = mergeRegionDeclarations(listOf(translated), listOf(declared, other))
        assertEquals(2, merged.size)
        val first = merged.first { it.region == id }
        assertEquals(setOf(RegionBehavior.Observe, RegionBehavior.ModifyResult), first.may)
        assertEquals(RegionOrder.Early, first.order)
        assertTrue(first.experimental)
        assertEquals(other, merged.first { it.region != id })
    }

    // --- JS engine intercepts ---

    private fun jsEntry(region: String = "session.output@1", may: String = "\"modify-args\""): JSONObject =
        JSONObject("""{"region":"$region","may":[$may],"experimental":true,"engine":"js","script":"hooks/output.js"}""")

    private fun withJs(entry: JSONObject = jsEntry()): JSONObject = base().also { it.getJSONArray("intercepts").put(entry) }

    @Test
    fun jsEntryOnAStreamIsAStaticScriptWithoutPhases() {
        val m = success(withJs())
        val entry = m.intercepts.last()
        assertEquals(InterceptEngine.Js, entry.engine)
        assertEquals("hooks/output.js", entry.script)
        assertTrue(entry.phases.isEmpty())
        assertEquals(setOf(RegionBehavior.ModifyArgs), entry.may)
    }

    @Test
    fun jsEntryNeedsNoProgram() {
        val doc = JSONObject(
            """
            {
              "schema": 3, "id": "dev.example.shout", "version": "1.0.0", "minAppVersion": 6,
              "name": {"en": "Shout"}, "summary": {"en": "S"}, "description": {"en": "D"},
              "developer": "Example", "license": "MIT", "source": "https://github.com/example/shout",
              "intercepts": [
                {"region": "session.input@1", "may": ["modify-args", "cancel"], "experimental": true,
                 "engine": "js", "script": "hooks/input.js"}
              ]
            }
            """.trimIndent(),
        )
        val m = success(doc)
        assertNull(m.contributions.program)
        assertEquals(InterceptEngine.Js, m.intercepts.single().engine)
    }

    @Test
    fun engineOnlyOnStreamsAndOnlyToRewrite() {
        assertProblem(Kind.EngineNotAllowed, "intercepts[5].engine") {
            it.getJSONArray("intercepts").put(jsEntry(region = "session.close@1", may = "\"observe\""))
        }
        assertProblem(Kind.EngineNotAllowed, "intercepts[5].may") {
            it.getJSONArray("intercepts").put(jsEntry(may = "\"observe\""))
        }
    }

    @Test
    fun engineWordScriptAndPhasesAreChecked() {
        assertProblem(Kind.UnknownValue, "intercepts[5].engine") {
            it.getJSONArray("intercepts").put(jsEntry().put("engine", "lua"))
        }
        assertProblem(Kind.WrongType, "intercepts[5].engine") {
            it.getJSONArray("intercepts").put(jsEntry().put("engine", 1))
        }
        assertProblem(Kind.MissingField, "intercepts[5].script") {
            it.getJSONArray("intercepts").put(jsEntry().apply { remove("script") })
        }
        assertProblem(Kind.InvalidPhases, "intercepts[5].phases") {
            it.getJSONArray("intercepts").put(jsEntry().put("phases", JSONArray(listOf("before"))))
        }
        // Rewriting output is an experimental behavior, as for programs.
        assertProblem(Kind.ExperimentalNotAccepted, "intercepts[5]") {
            it.getJSONArray("intercepts").put(jsEntry().apply { remove("experimental") })
        }
    }

    @Test
    fun enginePluginsNeedAGplCompatibleLicense() {
        val refused = ManifestProblem(Kind.LicenseNotGplCompatible, "license")
        assertTrue(refused in failure(withJs().put("license", "GPL-2.0-only")))
        assertTrue(refused in failure(withJs().put("license", "LicenseRef-Proprietary")))
        success(withJs().put("license", "MIT OR GPL-2.0-only"))
        success(withJs().put("license", "GPL-3.0-or-later"))
        // Without the engine the license is the plugin's own business (research D10).
        success(base().put("license", "LicenseRef-Proprietary"))
    }

    @Test
    fun gplCompatibilityReadsSimpleSpdxExpressions() {
        assertTrue(gplCompatibleLicense("Apache-2.0"))
        assertTrue(gplCompatibleLicense(" MIT "))
        assertTrue(gplCompatibleLicense("GPL-2.0-only OR MIT"))
        assertTrue(gplCompatibleLicense("MIT AND BSD-3-Clause"))
        assertFalse(gplCompatibleLicense("GPL-2.0-only"))
        assertFalse(gplCompatibleLicense("MIT AND GPL-2.0-only"))
        assertFalse(gplCompatibleLicense("MIT OR"))
        assertFalse(gplCompatibleLicense("MIT OR Apache-2.0 AND BSD-3-Clause"))
        assertFalse(gplCompatibleLicense("(MIT OR Apache-2.0)"))
        assertFalse(gplCompatibleLicense("GPL-2.0-only WITH Classpath-exception-2.0"))
    }
}
