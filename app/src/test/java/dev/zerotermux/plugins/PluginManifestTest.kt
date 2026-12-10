package dev.zerotermux.plugins

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import dev.zerotermux.plugins.data.ManifestResult
import dev.zerotermux.plugins.data.parsePluginManifest

private typealias ProblemKind = ManifestProblem.Kind

class PluginManifestTest {

    /** The app version the tests parse against; the base manifest asks for 1. */
    private val APP_VERSION = 1

    private val baseManifest = """
        {
          "schema": 1,
          "id": "dev.example.mirror",
          "version": "1.2.0",
          "minAppVersion": 1,
          "name": {"en": "Mirror switcher", "zh": "Mirror switcher zh"},
          "summary": {"en": "Measures apt mirrors and switches to a faster one."},
          "description": {"en": "Lists mirrors with measured speed and rewrites the source configuration."},
          "developer": "Example",
          "license": "Apache-2.0",
          "source": "https://github.com/example/mirror",
          "environments": ["debian", "ubuntu"],
          "capabilities": ["network", "modify-files"],
          "contributes": {
            "colorSchemes": [
              {"id": "dark", "name": {"en": "Mirror dark"}, "file": "colors/dark.json"}
            ],
            "extraKeys": [
              {"id": "dev", "name": {"en": "Dev keys"}, "file": "keys/dev.json"}
            ],
            "terminalActions": [
              {"id": "switch", "title": {"en": "Switch mirror"}, "script": "scripts/switch.sh"},
              {"id": "choose", "title": {"en": "Choose mirror"}, "panel": "mirrors"}
            ],
            "panels": [
              {"id": "mirrors", "title": {"en": "Mirrors"}, "schema": "panels/mirrors.json", "script": "scripts/mirrors.sh"}
            ],
            "infoRows": [
              {"id": "last", "label": {"en": "Last check"}, "script": "scripts/last.sh"}
            ],
            "runtimes": [
              {"id": "qemu", "name": {"en": "QEMU"}, "create": "rt/create.sh", "start": "rt/start.sh", "stop": "rt/stop.sh", "status": "rt/status.sh"}
            ],
            "backgroundTasks": [
              {"id": "backup", "title": {"en": "Nightly backup"}, "script": "scripts/backup.sh", "everyMinutes": 1440}
            ]
          }
        }
    """.trimIndent()

    private fun validManifest(): JSONObject = JSONObject(baseManifest)

    private fun parse(document: JSONObject, appVersion: Int = APP_VERSION): ManifestResult =
        parsePluginManifest(document.toString(), appVersion)

    /** Parses the base manifest mutated by [block] and returns it, failing on any problem. */
    private fun manifest(block: JSONObject.() -> Unit = {}): PluginManifest {
        val document = validManifest()
        document.block()
        val result = parse(document)
        check(result is ManifestResult.Success) { "expected a valid manifest, got $result" }
        return result.manifest
    }

    private fun failureOf(result: ManifestResult): List<ManifestProblem> {
        check(result is ManifestResult.Failure) { "expected Failure, got $result" }
        return result.problems
    }

    private fun assertProblems(result: ManifestResult, vararg expected: Pair<ProblemKind, String>) {
        val actual = failureOf(result).map { it.kind to it.path }.toSet()
        assertEquals(expected.toSet(), actual)
    }

    private fun firstOf(document: JSONObject, kind: String): JSONObject =
        document.getJSONObject("contributes").getJSONArray(kind).getJSONObject(0)

    @Test
    fun validManifestParses() {
        val m = manifest()
        assertEquals("dev.example.mirror", m.id)
        assertEquals("1.2.0", m.version)
        assertEquals(1, m.minAppVersion)
        assertEquals("Mirror switcher", m.name.en)
        assertEquals("Mirror switcher zh", m.name.zh)
        assertEquals("Example", m.developer)
        assertEquals("Apache-2.0", m.license)
        assertEquals("https://github.com/example/mirror", m.sourceUrl)
        assertEquals(setOf(PluginEnvironment.Debian, PluginEnvironment.Ubuntu), m.environments)
        assertEquals(setOf(PluginCapability.Network, PluginCapability.ModifyFiles), m.capabilities)
        val c = m.contributions
        assertEquals(1, c.colorSchemes.size)
        assertEquals(1, c.extraKeys.size)
        assertEquals(2, c.terminalActions.size)
        assertEquals(1, c.panels.size)
        assertEquals(1, c.infoRows.size)
        assertEquals(1, c.runtimes.size)
        assertEquals(1, c.backgroundTasks.size)
        assertEquals("scripts/switch.sh", c.terminalActions[0].script)
        assertEquals("mirrors", c.terminalActions[1].panel)
        assertEquals("panels/mirrors.json", c.panels[0].schema)
        assertEquals("scripts/mirrors.sh", c.panels[0].script)
        assertEquals("rt/create.sh", c.runtimes[0].create)
        assertEquals("rt/stop.sh", c.runtimes[0].stop)
        assertEquals(1440, c.backgroundTasks[0].everyMinutes)
    }

    @Test
    fun brokenJsonAndNonObjectDocumentsFail() {
        assertProblems(parsePluginManifest("", APP_VERSION), ProblemKind.InvalidJson to "")
        assertProblems(parsePluginManifest("{not json", APP_VERSION), ProblemKind.InvalidJson to "")
        assertProblems(parsePluginManifest("[1, 2]", APP_VERSION), ProblemKind.NotObject to "")
        assertProblems(parsePluginManifest("\"text\"", APP_VERSION), ProblemKind.NotObject to "")
        assertProblems(parsePluginManifest("null", APP_VERSION), ProblemKind.NotObject to "")
    }

    @Test
    fun schemaMustBeOne() {
        val missing = validManifest().apply { remove("schema") }
        assertProblems(parse(missing), ProblemKind.MissingField to "schema")
        // A newer schema means the manifest was written for a newer app: the version
        // gate answers before the strict checks run.
        val two = validManifest().apply { put("schema", 2) }
        assertEquals(ManifestResult.NewerAppRequired(2), parse(two))
        val zero = validManifest().apply { put("schema", 0) }
        assertProblems(parse(zero), ProblemKind.UnsupportedSchema to "schema")
        val text = validManifest().apply { put("schema", "1") }
        assertProblems(parse(text), ProblemKind.WrongType to "schema")
    }

    @Test
    fun pluginIdFollowsTheReverseDomainFormat() {
        val missing = validManifest().apply { remove("id") }
        assertProblems(parse(missing), ProblemKind.MissingField to "id")
        val numeric = validManifest().apply { put("id", 42) }
        assertProblems(parse(numeric), ProblemKind.WrongType to "id")
        for (bad in listOf("Dev.Example", "devexample", "ab", "a b.c", "a." + "b".repeat(120))) {
            val document = validManifest().apply { put("id", bad) }
            assertProblems(parse(document), ProblemKind.InvalidId to "id")
        }
        manifest { put("id", "dev_example.mirror-2") }
    }

    @Test
    fun versionMustBeSemanticVersioning() {
        val missing = validManifest().apply { remove("version") }
        assertProblems(parse(missing), ProblemKind.MissingField to "version")
        for (bad in listOf("1.2", "1.2.3.4", "v1.2.3", "1.2.x", "1.2.3-", "01.2.3")) {
            val document = validManifest().apply { put("version", bad) }
            assertProblems(parse(document), ProblemKind.InvalidVersion to "version")
        }
        manifest { put("version", "2.0.0-rc.1+build.5") }
    }

    @Test
    fun requiredTextsNeedEnglish() {
        for (field in listOf("name", "summary", "description")) {
            val missing = validManifest().apply { remove(field) }
            assertProblems(parse(missing), ProblemKind.MissingField to field)
            val plain = validManifest().apply { put(field, "text") }
            assertProblems(parse(plain), ProblemKind.WrongType to field)
            val noEn = validManifest().apply { put(field, JSONObject().put("zh", "zh text")) }
            assertProblems(parse(noEn), ProblemKind.InvalidText to "$field.en")
            val blankEn = validManifest().apply { put(field, JSONObject().put("en", "  ")) }
            assertProblems(parse(blankEn), ProblemKind.InvalidText to "$field.en")
            val numericEn = validManifest().apply { put(field, JSONObject().put("en", 5)) }
            assertProblems(parse(numericEn), ProblemKind.InvalidText to "$field.en")
            val badZh = validManifest().apply {
                put(field, JSONObject().put("en", "English").put("zh", 5))
            }
            assertProblems(parse(badZh), ProblemKind.WrongType to "$field.zh")
        }
    }

    @Test
    fun contributionTextsNeedEnglishToo() {
        val document = validManifest()
        firstOf(document, "panels").getJSONObject("title").remove("en")
        assertProblems(
            parse(document),
            ProblemKind.InvalidText to "contributes.panels[0].title.en",
        )
    }

    @Test
    fun developerLicenseAndSourceHaveTheirOwnRules() {
        for (field in listOf("developer", "license")) {
            val missing = validManifest().apply { remove(field) }
            assertProblems(parse(missing), ProblemKind.MissingField to field)
            val numeric = validManifest().apply { put(field, 7) }
            assertProblems(parse(numeric), ProblemKind.WrongType to field)
            val blank = validManifest().apply { put(field, "  ") }
            assertProblems(parse(blank), ProblemKind.EmptyValue to field)
        }
        val noSource = validManifest().apply { remove("source") }
        assertProblems(parse(noSource), ProblemKind.MissingField to "source")
        for (bad in listOf("http://example.com", "not a url", "ftp://example.com")) {
            val document = validManifest().apply { put("source", bad) }
            assertProblems(parse(document), ProblemKind.InvalidSource to "source")
        }
        manifest { put("source", "https://gitlab.com/example/mirror") }
    }

    @Test
    fun environmentsAndCapabilitiesTakeKnownValues() {
        val wrongType = validManifest().apply { put("environments", "debian") }
        assertProblems(parse(wrongType), ProblemKind.WrongType to "environments")
        val unknown = validManifest().apply {
            put("environments", JSONArray().put("debian").put("plan9"))
        }
        assertProblems(parse(unknown), ProblemKind.UnknownValue to "environments[1]")

        val m = manifest {
            put("environments", JSONArray().put("termux").put("alpine"))
            put("capabilities", JSONArray().put("background"))
        }
        assertEquals(setOf(PluginEnvironment.Termux, PluginEnvironment.Alpine), m.environments)
        assertEquals(setOf(PluginCapability.Background), m.capabilities)

        val absent = manifest {
            remove("environments")
            remove("capabilities")
        }
        assertNull(absent.environments)
        assertEquals(emptySet<PluginCapability>(), absent.capabilities)

        val wrongCapType = validManifest().apply { put("capabilities", "network") }
        assertProblems(parse(wrongCapType), ProblemKind.WrongType to "capabilities")
        val unknownCap = validManifest().apply {
            put("capabilities", JSONArray().put("network").put("root"))
        }
        assertProblems(parse(unknownCap), ProblemKind.UnknownValue to "capabilities[1]")
    }

    @Test
    fun contributesMustBeAnObjectOfArrays() {
        val wrongContributes = validManifest().apply { put("contributes", "x") }
        assertProblems(parse(wrongContributes), ProblemKind.WrongType to "contributes")
        val wrongArray = validManifest().apply {
            getJSONObject("contributes").put("colorSchemes", "x")
        }
        assertProblems(parse(wrongArray), ProblemKind.WrongType to "contributes.colorSchemes")
        val wrongItem = validManifest().apply {
            getJSONObject("contributes").getJSONArray("panels").put("not-an-object")
        }
        assertProblems(parse(wrongItem), ProblemKind.WrongType to "contributes.panels[1]")

        val empty = manifest {
            remove("contributes")
            remove("environments")
            remove("capabilities")
        }
        assertEquals(PluginContributions(), empty.contributions)
    }

    @Test
    fun contributionIdsAreUniqueWithinTheirKind() {
        val duplicate = validManifest().apply {
            getJSONObject("contributes").getJSONArray("colorSchemes").put(
                JSONObject("""{"id":"dark","name":{"en":"Again"},"file":"colors/again.json"}"""),
            )
        }
        assertProblems(
            parse(duplicate),
            ProblemKind.DuplicateId to "contributes.colorSchemes[1].id",
        )
        // The same id in another kind is a different namespace.
        manifest {
            getJSONObject("contributes").getJSONArray("extraKeys").put(
                JSONObject("""{"id":"dark","name":{"en":"Keys"},"file":"keys/dark.json"}"""),
            )
        }
        val missing = validManifest()
        firstOf(missing, "infoRows").remove("id")
        assertProblems(parse(missing), ProblemKind.MissingField to "contributes.infoRows[0].id")
    }

    @Test
    fun contributionIdsAreSingleSegments() {
        for (bad in listOf("Bad Id", "has.dot", "UPPER", "with space")) {
            val document = validManifest()
            firstOf(document, "infoRows").put("id", bad)
            assertProblems(parse(document), ProblemKind.InvalidId to "contributes.infoRows[0].id")
        }
        manifest {
            firstOf(this, "infoRows").put("id", "last_check-2")
        }
    }

    @Test
    fun filePathsStayInsideThePackage() {
        for (bad in listOf("/abs.json", "../x.json", "a/../b.json", "a\\b.json", "a//b.json", "a/./b.json", "")) {
            val document = validManifest()
            firstOf(document, "colorSchemes").put("file", bad)
            assertProblems(
                parse(document),
                ProblemKind.InvalidPath to "contributes.colorSchemes[0].file",
            )
        }
        manifest {
            firstOf(this, "colorSchemes").put("file", "colors/nested/dark.json")
        }
    }

    @Test
    fun terminalActionNeedsScriptOrPanel() {
        val noTarget = validManifest()
        firstOf(noTarget, "terminalActions").remove("script")
        assertProblems(parse(noTarget), ProblemKind.NoAction to "contributes.terminalActions[0]")

        val unknownPanel = validManifest()
        firstOf(unknownPanel, "terminalActions").apply {
            remove("script")
            put("panel", "missing")
        }
        assertProblems(
            parse(unknownPanel),
            ProblemKind.UnknownPanel to "contributes.terminalActions[0].panel",
        )

        // Both targets at once are rejected: only one of script and panel may run.
        val both = validManifest()
        firstOf(both, "terminalActions").put("panel", "mirrors")
        assertProblems(
            parse(both),
            ProblemKind.ConflictingAction to "contributes.terminalActions[0]",
        )
    }

    @Test
    fun panelReferencesMustNameADeclaredPanel() {
        // Removing the panels array leaves the action's panel reference dangling.
        val document = validManifest()
        document.getJSONObject("contributes").remove("panels")
        assertProblems(
            parse(document),
            ProblemKind.UnknownPanel to "contributes.terminalActions[1].panel",
        )
    }

    @Test
    fun environmentActionsFollowTheTerminalActionRules() {
        val document = validManifest()
        document.getJSONObject("contributes").put(
            "environmentActions",
            JSONArray()
                .put(JSONObject("""{"id":"clean","title":{"en":"Clean"},"script":"scripts/clean.sh","run":"session"}"""))
                .put(JSONObject("""{"id":"pick","title":{"en":"Pick"},"panel":"mirrors"}""")),
        )
        val result = parse(document)
        check(result is ManifestResult.Success) { "expected a valid manifest, got $result" }
        val actions = result.manifest.contributions.environmentActions
        assertEquals(2, actions.size)
        assertEquals("scripts/clean.sh", actions[0].script)
        assertEquals(PluginRunMode.Session, actions[0].run)
        assertEquals("mirrors", actions[1].panel)
        assertNull(actions[1].run)

        val noTarget = validManifest()
        noTarget.getJSONObject("contributes").put(
            "environmentActions",
            JSONArray().put(JSONObject("""{"id":"x","title":{"en":"X"}}""")),
        )
        assertProblems(
            parse(noTarget),
            ProblemKind.NoAction to "contributes.environmentActions[0]",
        )

        val both = validManifest()
        both.getJSONObject("contributes").put(
            "environmentActions",
            JSONArray().put(
                JSONObject("""{"id":"x","title":{"en":"X"},"script":"s.sh","panel":"mirrors"}"""),
            ),
        )
        assertProblems(
            parse(both),
            ProblemKind.ConflictingAction to "contributes.environmentActions[0]",
        )

        val unknownPanel = validManifest()
        unknownPanel.getJSONObject("contributes").put(
            "environmentActions",
            JSONArray().put(JSONObject("""{"id":"x","title":{"en":"X"},"panel":"missing"}""")),
        )
        assertProblems(
            parse(unknownPanel),
            ProblemKind.UnknownPanel to "contributes.environmentActions[0].panel",
        )

        val badRun = validManifest()
        badRun.getJSONObject("contributes").put(
            "environmentActions",
            JSONArray().put(
                JSONObject("""{"id":"x","title":{"en":"X"},"script":"s.sh","run":"foreground"}"""),
            ),
        )
        assertProblems(
            parse(badRun),
            ProblemKind.UnknownValue to "contributes.environmentActions[0].run",
        )
        val wrongRunType = validManifest()
        wrongRunType.getJSONObject("contributes").put(
            "environmentActions",
            JSONArray().put(
                JSONObject("""{"id":"x","title":{"en":"X"},"script":"s.sh","run":1}"""),
            ),
        )
        assertProblems(
            parse(wrongRunType),
            ProblemKind.WrongType to "contributes.environmentActions[0].run",
        )
    }

    @Test
    fun settingsMustNameADeclaredPanel() {
        val m = manifest { put("settings", "mirrors") }
        assertEquals("mirrors", m.settings)

        val missing = validManifest().apply { put("settings", "missing") }
        assertProblems(parse(missing), ProblemKind.UnknownPanel to "settings")

        // settings without any panels declared points nowhere.
        val noPanels = validManifest()
        noPanels.getJSONObject("contributes").remove("panels")
        noPanels.put("settings", "mirrors")
        assertProblems(
            parse(noPanels),
            ProblemKind.UnknownPanel to "settings",
            ProblemKind.UnknownPanel to "contributes.terminalActions[1].panel",
        )

        val wrongType = validManifest().apply { put("settings", 3) }
        assertProblems(parse(wrongType), ProblemKind.WrongType to "settings")

        val absent = manifest { remove("settings") }
        assertNull(absent.settings)
    }

    @Test
    fun backgroundTaskIntervalHasAMinimum() {
        val missing = validManifest()
        firstOf(missing, "backgroundTasks").remove("everyMinutes")
        assertProblems(
            parse(missing),
            ProblemKind.MissingField to "contributes.backgroundTasks[0].everyMinutes",
        )
        val tooSoon = validManifest()
        firstOf(tooSoon, "backgroundTasks").put("everyMinutes", 10)
        assertProblems(
            parse(tooSoon),
            ProblemKind.InvalidInterval to "contributes.backgroundTasks[0].everyMinutes",
        )
        val text = validManifest()
        firstOf(text, "backgroundTasks").put("everyMinutes", "hourly")
        assertProblems(
            parse(text),
            ProblemKind.WrongType to "contributes.backgroundTasks[0].everyMinutes",
        )
        manifest {
            firstOf(this, "backgroundTasks").put("everyMinutes", 15)
        }
    }

    @Test
    fun runtimeNeedsAllFourScripts() {
        for (script in listOf("create", "start", "stop", "status")) {
            val document = validManifest()
            firstOf(document, "runtimes").remove(script)
            assertProblems(
                parse(document),
                ProblemKind.MissingField to "contributes.runtimes[0].$script",
            )
        }
        val badPath = validManifest()
        firstOf(badPath, "runtimes").put("stop", "../stop.sh")
        assertProblems(
            parse(badPath),
            ProblemKind.InvalidPath to "contributes.runtimes[0].stop",
        )
    }

    @Test
    fun collectsEveryProblemAtOnce() {
        val document = validManifest().apply {
            put("id", "Bad Id")
            put("version", "1.2")
            put("license", "")
            put("source", "http://example.com")
            remove("name")
            put("environments", JSONArray().put("plan9"))
            firstOf(this, "colorSchemes").put("file", "../x.json")
            firstOf(this, "backgroundTasks").put("everyMinutes", 5)
        }
        assertProblems(
            parse(document),
            ProblemKind.InvalidId to "id",
            ProblemKind.InvalidVersion to "version",
            ProblemKind.EmptyValue to "license",
            ProblemKind.InvalidSource to "source",
            ProblemKind.MissingField to "name",
            ProblemKind.UnknownValue to "environments[0]",
            ProblemKind.InvalidPath to "contributes.colorSchemes[0].file",
            ProblemKind.InvalidInterval to "contributes.backgroundTasks[0].everyMinutes",
        )
    }

    @Test
    fun otherEnvironmentAndFeedbackUrlAreAccepted() {
        val m = manifest {
            put("environments", JSONArray().put("other"))
            put("feedback", "https://github.com/example/mirror/issues")
        }
        assertEquals(setOf(PluginEnvironment.Other), m.environments)
        assertEquals("https://github.com/example/mirror/issues", m.feedbackUrl)

        val absent = manifest { remove("feedback") }
        assertNull(absent.feedbackUrl)
    }

    @Test
    fun feedbackMustBeAnHttpsUrlWhenPresent() {
        val wrongType = validManifest().apply { put("feedback", 7) }
        assertProblems(parse(wrongType), ProblemKind.WrongType to "feedback")
        for (bad in listOf("http://example.com/issues", "not a url", "")) {
            val document = validManifest().apply { put("feedback", bad) }
            assertProblems(parse(document), ProblemKind.InvalidSource to "feedback")
        }
    }

    @Test
    fun documentMustBeASingleJsonValue() {
        // Trailing content after the value is not a manifest.
        assertProblems(
            parsePluginManifest(validManifest().toString() + " garbage", APP_VERSION),
            ProblemKind.InvalidJson to "",
        )
        // Whitespace after the value is fine: manifest files end with a newline.
        // JSONTokener.more() does not skip it on Android, so the end check must
        // not rely on it.
        assertTrue(
            parsePluginManifest(validManifest().toString() + "\n  \n", APP_VERSION) is ManifestResult.Success,
        )
        // Nesting deeper than the parser's recursion budget is rejected before parsing.
        val deep = "[".repeat(200) + "]".repeat(200)
        assertProblems(parsePluginManifest(deep, APP_VERSION), ProblemKind.InvalidJson to "")
    }

    @Test
    fun pluginIdCannotStartWithADotOrDash() {
        for (bad in listOf(".dev.example", "-dev.example", "_dev.example")) {
            val document = validManifest().apply { put("id", bad) }
            assertProblems(parse(document), ProblemKind.InvalidId to "id")
        }
    }

    @Test
    fun declaredChangesListsInterfaceAndExecution() {
        val changes = declaredChanges(manifest())
        assertEquals(
            listOf(
                ContributionKind.ColorScheme,
                ContributionKind.ExtraKeys,
                ContributionKind.TerminalAction,
                ContributionKind.Panel,
                ContributionKind.InfoRow,
                ContributionKind.Runtime,
                ContributionKind.BackgroundTask,
            ),
            changes.ui,
        )
        assertEquals(
            listOf(
                PluginExecChange.AccessNetwork,
                PluginExecChange.ModifyFiles,
                PluginExecChange.RunScripts,
            ),
            changes.exec,
        )
    }

    @Test
    fun declaredChangesDataOnlyPluginRunsNothing() {
        val m = manifest {
            val contributes = getJSONObject("contributes")
            listOf("extraKeys", "terminalActions", "panels", "infoRows", "runtimes", "backgroundTasks")
                .forEach { contributes.remove(it) }
            remove("capabilities")
        }
        val changes = declaredChanges(m)
        assertEquals(listOf(ContributionKind.ColorScheme), changes.ui)
        assertEquals(emptyList<PluginExecChange>(), changes.exec)
    }

    @Test
    fun declaredChangesBackgroundTaskRunsInBackground() {
        val m = manifest {
            put("capabilities", JSONArray().put("background"))
            val contributes = getJSONObject("contributes")
            listOf("colorSchemes", "extraKeys", "terminalActions", "panels", "infoRows", "runtimes")
                .forEach { contributes.remove(it) }
        }
        val changes = declaredChanges(m)
        assertEquals(listOf(ContributionKind.BackgroundTask), changes.ui)
        assertEquals(
            listOf(PluginExecChange.RunInBackground, PluginExecChange.RunScripts),
            changes.exec,
        )
    }

    @Test
    fun capabilityChangesFindsWhatAnUpdateAdds() {
        val old = manifest {
            remove("capabilities")
            val contributes = getJSONObject("contributes")
            listOf("extraKeys", "terminalActions", "panels", "infoRows", "runtimes", "backgroundTasks")
                .forEach { contributes.remove(it) }
        }
        val added = capabilityChanges(old, manifest())
        assertEquals(
            listOf(PluginCapability.Network, PluginCapability.ModifyFiles),
            added.addedCapabilities,
        )
        assertEquals(
            listOf(
                ContributionKind.ExtraKeys,
                ContributionKind.TerminalAction,
                ContributionKind.Panel,
                ContributionKind.InfoRow,
                ContributionKind.Runtime,
                ContributionKind.BackgroundTask,
            ),
            added.addedContributions,
        )
        val removed = capabilityChanges(manifest(), old)
        assertEquals(emptyList<PluginCapability>(), removed.addedCapabilities)
        assertEquals(emptyList<ContributionKind>(), removed.addedContributions)
    }

    @Test
    fun compareVersionsOrdersTheNumericCore() {
        assertTrue(compareVersions("1.0.0", "2.0.0") < 0)
        assertTrue(compareVersions("2.0.0", "1.0.0") > 0)
        assertEquals(0, compareVersions("1.2.3", "1.2.3"))
        assertTrue(compareVersions("1.2.0", "1.10.0") < 0)
        assertTrue(compareVersions("1.10.0", "1.2.0") > 0)
        assertTrue(compareVersions("0.9.4", "1.0.0") < 0)
    }

    @Test
    fun compareVersionsSortsPrereleaseBelowRelease() {
        assertTrue(compareVersions("1.0.0-rc.1", "1.0.0") < 0)
        assertTrue(compareVersions("1.0.0", "1.0.0-rc.1") > 0)
        assertEquals(0, compareVersions("1.0.0-rc.1", "1.0.0-rc.1"))
        assertTrue(compareVersions("1.0.0-alpha", "1.0.0-alpha.1") < 0)
        assertTrue(compareVersions("1.0.0-alpha.1", "1.0.0-alpha.beta") < 0)
        assertTrue(compareVersions("1.0.0-beta.2", "1.0.0-beta.11") < 0)
        assertTrue(compareVersions("1.0.0-rc.1", "1.0.0-beta") > 0)
    }

    @Test
    fun compareVersionsIgnoresBuildMetadata() {
        assertEquals(0, compareVersions("1.0.0+build.1", "1.0.0"))
        assertEquals(0, compareVersions("1.0.0-rc.1+a", "1.0.0-rc.1+b"))
    }

    @Test
    fun compareVersionsTreatsUnparseableAsEqual() {
        assertEquals(0, compareVersions("not-a-version", "1.0.0"))
        assertEquals(0, compareVersions("1.0", "2.0.0"))
        assertEquals(0, compareVersions("1.0.0", "1.0.0.1"))
    }

    @Test
    fun isSemanticVersionAcceptsOnlySemver() {
        assertTrue(isSemanticVersion("1.2.3"))
        assertTrue(isSemanticVersion("0.0.1-rc.1+build.5"))
        assertFalse(isSemanticVersion("1.2"))
        assertFalse(isSemanticVersion("01.2.3"))
        assertFalse(isSemanticVersion("1.2.3.4"))
        assertFalse(isSemanticVersion("1.2.3-01"))
    }

    @Test
    fun newerSchemaAsksForNewerAppBeforeOtherChecks() {
        // A schema this app cannot read must not surface as manifest problems.
        val document = validManifest().apply { put("schema", 2) }
        val result = parse(document)
        assertEquals(ManifestResult.NewerAppRequired(2), result)
    }

    @Test
    fun minAppVersionAboveCurrentAsksForNewerApp() {
        val document = validManifest().apply { put("minAppVersion", 3) }
        val result = parse(document, appVersion = 2)
        assertEquals(ManifestResult.NewerAppRequired(3), result)
    }

    @Test
    fun minAppVersionEqualToCurrentParses() {
        val document = validManifest().apply { put("minAppVersion", 2) }
        val result = parse(document, appVersion = 2)
        check(result is ManifestResult.Success) { "expected Success, got $result" }
    }

    @Test
    fun missingMinAppVersionDoesNotGate() {
        // The gate only reads fields it understands; strict parsing reports the missing one.
        val document = validManifest().apply { remove("minAppVersion") }
        val result = parse(document)
        assertTrue(result is ManifestResult.Success || result is ManifestResult.Failure)
    }
}
