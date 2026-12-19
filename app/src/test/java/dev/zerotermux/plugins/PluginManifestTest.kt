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
import dev.zerotermux.plugins.host.HostCapability

private typealias ProblemKind = ManifestProblem.Kind

class PluginManifestTest {

    /** The app version the tests parse against; the base manifest asks for 1. */
    private val APP_VERSION = 1

    private val baseManifest = """
        {
          "schema": 2,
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
        assertEquals("Mirror switcher", m.name.texts["en"])
        assertEquals("Mirror switcher zh", m.name.texts["zh"])
        assertEquals("Example", m.developer)
        assertEquals("Apache-2.0", m.license)
        assertEquals("https://github.com/example/mirror", m.sourceUrl)
        assertEquals(setOf("debian", "ubuntu"), m.environments)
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
    fun schemaMustBeTwo() {
        val missing = validManifest().apply { remove("schema") }
        assertProblems(parse(missing), ProblemKind.MissingField to "schema")
        // Schema 1 is a version this app no longer runs: a hard failure, not the
        // newer-app gate. A schema above 2 means the manifest was written for a
        // newer app: the version gate answers before the strict checks run.
        val one = validManifest().apply { put("schema", 1) }
        assertProblems(parse(one), ProblemKind.UnsupportedSchema to "schema")
        val three = validManifest().apply { put("schema", 3) }
        assertEquals(ManifestResult.NewerAppRequired(2), parse(three))
        val zero = validManifest().apply { put("schema", 0) }
        assertProblems(parse(zero), ProblemKind.UnsupportedSchema to "schema")
        val text = validManifest().apply { put("schema", "2") }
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
            assertProblems(
                parse(numericEn),
                ProblemKind.WrongType to "$field.en",
                ProblemKind.InvalidText to "$field.en",
            )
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
    fun textObjectsTakeAnyBcp47Tag() {
        val m = manifest {
            put(
                "name",
                JSONObject()
                    .put("en", "Mirror switcher")
                    .put("fr-CA", "Sélecteur de miroir")
                    .put("zh-Hant", "映像切換器"),
            )
        }
        assertEquals("Sélecteur de miroir", m.name.texts["fr-CA"])
        assertEquals("映像切換器", m.name.texts["zh-Hant"])
        // English may be spelled in any letter case and still counts as the fallback.
        val upper = manifest {
            put("summary", JSONObject().put("EN", "Uppercase english"))
        }
        assertEquals("Uppercase english", upper.summary.resolve("fr"))
    }

    @Test
    fun localizedTextResolvesFullTagThenLanguageThenEnglish() {
        val text = LocalizedText(
            mapOf("en" to "English", "zh" to "中文", "fr" to "Français", "fr-CA" to "Français canadien"),
        )
        assertEquals("Français canadien", text.resolve("fr-CA"))
        assertEquals("Français", text.resolve("fr-FR"))
        assertEquals("中文", text.resolve("zh-CN"))
        assertEquals("English", text.resolve("de-DE"))
        assertEquals("English", text.resolve(""))
        // Tag matching ignores letter case, like the parser's en check.
        assertEquals("Français canadien", text.resolve("FR-ca"))
    }

    @Test
    fun environmentsTakeAnyOsReleaseWord() {
        val wrongType = validManifest().apply { put("environments", "debian") }
        assertProblems(parse(wrongType), ProblemKind.WrongType to "environments")
        val blank = validManifest().apply {
            put("environments", JSONArray().put("debian").put("  "))
        }
        assertProblems(parse(blank), ProblemKind.EmptyValue to "environments[1]")
        val nonString = validManifest().apply {
            put("environments", JSONArray().put("debian").put(5))
        }
        assertProblems(parse(nonString), ProblemKind.WrongType to "environments[1]")

        // The os set is open-ended: any non-blank word is a valid declaration, and
        // matching against a guest's os-release happens at runtime, not here.
        val m = manifest {
            put("environments", JSONArray().put("DeBIAN").put("termux").put("my-custom-os"))
            put("capabilities", JSONArray().put("background"))
        }
        assertEquals(setOf("debian", "termux", "my-custom-os"), m.environments)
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
    fun requiresParsesRootAndCommands() {
        val m = manifest {
            put(
                "requires",
                JSONObject()
                    .put("root", true)
                    .put(
                        "commands",
                        JSONArray()
                            .put(
                                JSONObject()
                                    .put("name", "bash")
                                    .put("packages", JSONObject().put("apt", "bash").put("apk", "bash")),
                            )
                            .put(
                                JSONObject()
                                    .put("name", "rsync")
                                    .put("packages", JSONObject().put("xbps", "rsync")),
                            ),
                    ),
            )
        }
        assertTrue(m.requires.root)
        assertEquals(
            listOf(
                RequiredCommand("bash", mapOf("apt" to "bash", "apk" to "bash")),
                RequiredCommand("rsync", mapOf("xbps" to "rsync")),
            ),
            m.requires.commands,
        )

        // Absent requires parses to no requirements.
        val absent = manifest { remove("requires") }
        assertEquals(PluginRequires(), absent.requires)
    }

    @Test
    fun requiresRejectsBadShapes() {
        val wrongType = validManifest().apply { put("requires", "root") }
        assertProblems(parse(wrongType), ProblemKind.WrongType to "requires")
        val badRoot = validManifest().apply {
            put("requires", JSONObject().put("root", "yes"))
        }
        assertProblems(parse(badRoot), ProblemKind.WrongType to "requires.root")
        val badCommands = validManifest().apply {
            put("requires", JSONObject().put("commands", "bash"))
        }
        assertProblems(parse(badCommands), ProblemKind.WrongType to "requires.commands")

        // A packages key must be a known package manager.
        val unknownManager = validManifest().apply {
            put(
                "requires",
                JSONObject().put(
                    "commands",
                    JSONArray().put(
                        JSONObject()
                            .put("name", "bash")
                            .put("packages", JSONObject().put("apt", "bash").put("nix", "bash")),
                    ),
                ),
            )
        }
        assertProblems(parse(unknownManager), ProblemKind.UnknownValue to "requires.commands[0].packages.nix")

        // Every command needs a name and a packages object.
        val missingPackages = validManifest().apply {
            put(
                "requires",
                JSONObject().put(
                    "commands",
                    JSONArray().put(JSONObject().put("name", "bash")),
                ),
            )
        }
        assertProblems(parse(missingPackages), ProblemKind.MissingField to "requires.commands[0].packages")
        val blankName = validManifest().apply {
            put(
                "requires",
                JSONObject().put(
                    "commands",
                    JSONArray().put(
                        JSONObject().put("name", " ").put("packages", JSONObject().put("apt", "bash")),
                    ),
                ),
            )
        }
        assertProblems(parse(blankName), ProblemKind.EmptyValue to "requires.commands[0].name")
        val blankPackage = validManifest().apply {
            put(
                "requires",
                JSONObject().put(
                    "commands",
                    JSONArray().put(
                        JSONObject()
                            .put("name", "bash")
                            .put("packages", JSONObject().put("apt", " ")),
                    ),
                ),
            )
        }
        assertProblems(parse(blankPackage), ProblemKind.EmptyValue to "requires.commands[0].packages.apt")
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
    fun runModeParsesOnActionsAndPanels() {
        // Absent means background; "session" opens a terminal session instead.
        val plain = manifest()
        assertEquals(PluginRunMode.Background, plain.contributions.terminalActions[0].run)
        assertEquals(PluginRunMode.Background, plain.contributions.panels[0].run)

        val session = manifest {
            firstOf(this, "terminalActions").put("run", "session")
            firstOf(this, "panels").put("run", "session")
        }
        assertEquals(PluginRunMode.Session, session.contributions.terminalActions[0].run)
        assertEquals(PluginRunMode.Session, session.contributions.panels[0].run)

        val bad = validManifest()
        firstOf(bad, "terminalActions").put("run", "foreground")
        assertProblems(
            parse(bad),
            ProblemKind.UnknownValue to "contributes.terminalActions[0].run",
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
            put("environments", JSONArray().put(5))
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
            ProblemKind.WrongType to "environments[0]",
            ProblemKind.InvalidPath to "contributes.colorSchemes[0].file",
            ProblemKind.InvalidInterval to "contributes.backgroundTasks[0].everyMinutes",
        )
    }

    @Test
    fun otherEnvironmentWordsAndFeedbackUrlAreAccepted() {
        val m = manifest {
            put("environments", JSONArray().put("my-custom-os"))
            put("feedback", "https://github.com/example/mirror/issues")
        }
        assertEquals(setOf("my-custom-os"), m.environments)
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
    fun iconMustBePackageRelativePathWhenPresent() {
        val m = manifest { put("icon", "assets/icon.svg") }
        assertEquals("assets/icon.svg", m.icon)

        val absent = manifest { remove("icon") }
        assertNull(absent.icon)

        val wrongType = validManifest().apply { put("icon", 42) }
        assertProblems(parse(wrongType), ProblemKind.WrongType to "icon")

        for (bad in listOf("", "/icon.svg", "../icon.svg", "./icon.svg", "icons\\icon.svg")) {
            val document = validManifest().apply { put("icon", bad) }
            assertProblems(parse(document), ProblemKind.InvalidPath to "icon")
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
    fun declaredChangesNamesPagesServicesMcpToolsAndEnvironmentChanges() {
        val m = manifest {
            put("capabilities", JSONArray().put("modify-environment"))
            put(
                "contributes",
                JSONObject()
                    .put(
                        "pages",
                        JSONArray().put(
                            JSONObject().put("id", "main").put("title", JSONObject().put("en", "Main"))
                                .put("file", "pages/main.json").put("script", "scripts/page.sh"),
                        ),
                    )
                    .put(
                        "extraKeyAdditions",
                        JSONArray().put(
                            JSONObject().put("id", "ops").put("name", JSONObject().put("en", "Ops"))
                                .put("keys", JSONArray().put(JSONObject().put("type", "text").put("text", "ls"))),
                        ),
                    )
                    .put(
                        "services",
                        JSONArray().put(
                            JSONObject().put("id", "svc").put("name", JSONObject().put("en", "Svc"))
                                .put("script", "scripts/svc.sh"),
                        ),
                    )
                    .put(
                        "mcpTools",
                        JSONArray().put(
                            JSONObject().put("id", "echo").put("name", "probe_echo")
                                .put("description", JSONObject().put("en", "Echo"))
                                .put("inputSchema", JSONObject().put("type", "object"))
                                .put("script", "scripts/mcp.sh").put("permission", "read"),
                        ),
                    ),
            )
        }
        val changes = declaredChanges(m)
        // Pages no longer pass as panels, and key additions are listed apart from layouts.
        assertEquals(
            listOf(
                ContributionKind.ExtraKeyAddition,
                ContributionKind.Page,
                ContributionKind.Service,
                ContributionKind.McpTool,
            ),
            changes.ui,
        )
        assertEquals(
            listOf(PluginExecChange.ModifyEnvironment, PluginExecChange.RunScripts),
            changes.exec,
        )
        val added = capabilityChanges(manifest(), m)
        assertTrue(added.addedModifyEnvironment)
        assertTrue(ContributionKind.McpTool in added.addedContributions)
    }

    @Test
    fun declaredChangesListsEveryHostCapabilityInTheRunsGroup() {
        val m = manifest {
            put(
                "capabilities",
                JSONArray(HostCapability.entries.map { it.wireName }),
            )
        }
        val changes = declaredChanges(m)
        assertEquals(HostCapability.entries, changes.hostCapabilities)
        // The "Runs" group shows each ability next to the execution reach, with its own text.
        assertEquals(
            changes.exec.map { it.labelRes } + HostCapability.entries.map { it.labelRes },
            changes.execLabels,
        )
        assertEquals(HostCapability.entries.size, HostCapability.entries.map { it.labelRes }.toSet().size)
    }

    @Test
    fun updateNamesNewlyDeclaredHostCapabilitiesAndKeyAdditions() {
        val withHost = manifest {
            put("capabilities", JSONArray().put("notify").put("vibrate"))
            getJSONObject("contributes").put(
                "extraKeyAdditions",
                JSONArray().put(
                    JSONObject().put("id", "ops").put("name", JSONObject().put("en", "Ops"))
                        .put("keys", JSONArray().put(JSONObject().put("type", "text").put("text", "ls"))),
                ),
            )
        }
        val added = capabilityChanges(manifest(), withHost)
        assertEquals(listOf(HostCapability.Notify, HostCapability.Vibrate), added.addedHostCapabilities)
        assertTrue(ContributionKind.ExtraKeyAddition in added.addedContributions)
        // Nothing is newly added when the previous version already declared them.
        val again = capabilityChanges(withHost, withHost)
        assertTrue(again.addedHostCapabilities.isEmpty())
        assertFalse(ContributionKind.ExtraKeyAddition in again.addedContributions)
    }

    @Test
    fun scriptContributionsFlagCoversEveryScriptKind() {
        // The "plugin has script contributions" data the interface reads (plugin-protocol-v2 §10).
        assertTrue(manifest().hasScriptContributions)
        assertFalse(manifest().dataOnly)
        val dataOnly = manifest {
            val contributes = getJSONObject("contributes")
            listOf("terminalActions", "panels", "infoRows", "runtimes", "backgroundTasks")
                .forEach { contributes.remove(it) }
        }
        assertFalse(dataOnly.hasScriptContributions)
        assertTrue(dataOnly.dataOnly)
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
        val document = validManifest().apply { put("schema", 3) }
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

    private fun manifestWithServices(vararg items: String): JSONObject {
        val document = validManifest()
        val array = JSONArray()
        items.forEach { array.put(JSONObject(it)) }
        document.getJSONObject("contributes").put("services", array)
        return document
    }

    @Test
    fun servicesParseIdNameAndScript() {
        val m = manifest {
            getJSONObject("contributes").put(
                "services",
                JSONArray().put(
                    JSONObject("""{"id":"web","name":{"en":"Web","zh":"网页"},"script":"svc/web.sh"}"""),
                ),
            )
        }
        val s = m.contributions.services.single()
        assertEquals("web", s.id)
        assertEquals("Web", s.name.texts["en"])
        assertEquals("网页", s.name.texts["zh"])
        assertEquals("svc/web.sh", s.script)
    }

    @Test
    fun servicesValidateLikeOtherContributions() {
        assertProblems(
            parse(manifestWithServices("""{"id":"web","name":{"en":"Web"}}""")),
            ProblemKind.MissingField to "contributes.services[0].script",
        )
        assertProblems(
            parse(manifestWithServices("""{"id":"web","name":{"en":"Web"},"script":"../escape.sh"}""")),
            ProblemKind.InvalidPath to "contributes.services[0].script",
        )
        assertProblems(
            parse(manifestWithServices("""{"id":"web","name":{"zh":"网页"},"script":"svc/web.sh"}""")),
            ProblemKind.InvalidText to "contributes.services[0].name.en",
        )
        assertProblems(
            parse(
                manifestWithServices(
                    """{"id":"web","name":{"en":"A"},"script":"a.sh"}""",
                    """{"id":"web","name":{"en":"B"},"script":"b.sh"}""",
                ),
            ),
            ProblemKind.DuplicateId to "contributes.services[1].id",
        )
        val notArray = validManifest().apply {
            getJSONObject("contributes").put("services", JSONObject())
        }
        assertProblems(parse(notArray), ProblemKind.WrongType to "contributes.services")
    }

    @Test
    fun dataSourcesAcceptAFileOrAScript() {
        val m = manifest {
            firstOf(this, "colorSchemes").apply {
                remove("file")
                put("script", "scripts/scheme.sh")
            }
            firstOf(this, "extraKeys").apply {
                remove("file")
                put("script", "scripts/keys.sh")
            }
        }
        assertNull(m.contributions.colorSchemes[0].file)
        assertEquals("scripts/scheme.sh", m.contributions.colorSchemes[0].script)
        assertEquals("scripts/keys.sh", m.contributions.extraKeys[0].script)
        // Script-sourced data counts as script contributions like any other.
        assertTrue(m.hasScriptContributions)
    }

    @Test
    fun dataSourcesNeedExactlyOneOfFileOrScript() {
        // Neither source.
        val neither = validManifest()
        firstOf(neither, "colorSchemes").remove("file")
        assertProblems(
            parse(neither),
            ProblemKind.ConflictingSource to "contributes.colorSchemes[0]",
        )
        // Both sources.
        val both = validManifest()
        firstOf(both, "colorSchemes").put("script", "scripts/scheme.sh")
        assertProblems(
            parse(both),
            ProblemKind.ConflictingSource to "contributes.colorSchemes[0]",
        )
        // Null counts as absent on both sides: file plus script:null stays file-only.
        val nullScript = validManifest()
        firstOf(nullScript, "colorSchemes").put("script", JSONObject.NULL)
        check(parse(nullScript) is ManifestResult.Success) { "file + script:null must parse" }
        // script:null alone leaves the source empty.
        val onlyNull = validManifest()
        firstOf(onlyNull, "colorSchemes").apply {
            remove("file")
            put("script", JSONObject.NULL)
        }
        assertProblems(
            parse(onlyNull),
            ProblemKind.ConflictingSource to "contributes.colorSchemes[0]",
        )
        // A malformed value still counts as present for the exclusivity check.
        val badBoth = validManifest()
        firstOf(badBoth, "extraKeys").put("script", 5)
        assertProblems(
            parse(badBoth),
            ProblemKind.WrongType to "contributes.extraKeys[0].script",
            ProblemKind.ConflictingSource to "contributes.extraKeys[0]",
        )
    }

    @Test
    fun extraKeyAdditionsAppendTextScriptAndPageKeys() {
        val m = manifest {
            getJSONObject("contributes").put(
                "extraKeyAdditions",
                JSONArray().put(
                    JSONObject()
                        .put("id", "ops")
                        .put("name", JSONObject().put("en", "Ops keys"))
                        .put(
                            "keys",
                            JSONArray()
                                .put(JSONObject().put("type", "text").put("text", "sudo -i"))
                                .put(
                                    JSONObject()
                                        .put("type", "script")
                                        .put("script", "scripts/op.sh")
                                        .put("label", JSONObject().put("en", "Run op"))
                                        .put("icon", "play")
                                        .put("run", "session"),
                                )
                                .put(
                                    JSONObject()
                                        .put("type", "page")
                                        .put("page", "mirrors")
                                        .put("icon", "server"),
                                ),
                        ),
                ),
            )
        }
        val addition = m.contributions.extraKeyAdditions.single()
        assertEquals("ops", addition.id)
        assertEquals(3, addition.keys.size)
        val text = addition.keys[0] as ExtraKeySpec.Text
        assertEquals("sudo -i", text.text)
        val script = addition.keys[1] as ExtraKeySpec.Script
        assertEquals("scripts/op.sh", script.script)
        assertEquals("Run op", script.label?.texts?.get("en"))
        assertEquals(PluginIcon.Play, script.icon)
        assertEquals(PluginRunMode.Session, script.run)
        val page = addition.keys[2] as ExtraKeySpec.Page
        assertEquals("mirrors", page.page)
        assertEquals(PluginIcon.Server, page.icon)
        assertNull(page.label)
        assertTrue(m.hasScriptContributions)
    }

    @Test
    fun extraKeyAdditionsValidateEveryKey() {
        fun documentWith(keys: JSONArray): JSONObject {
            val document = validManifest()
            document.getJSONObject("contributes").put(
                "extraKeyAdditions",
                JSONArray().put(
                    JSONObject()
                        .put("id", "ops")
                        .put("name", JSONObject().put("en", "Ops keys"))
                        .put("keys", keys),
                ),
            )
            return document
        }

        // keys is required and must hold at least one key.
        val missingKeys = validManifest()
        missingKeys.getJSONObject("contributes").put(
            "extraKeyAdditions",
            JSONArray().put(JSONObject().put("id", "ops").put("name", JSONObject().put("en", "Ops"))),
        )
        assertProblems(
            parse(missingKeys),
            ProblemKind.MissingField to "contributes.extraKeyAdditions[0].keys",
        )
        assertProblems(
            parse(documentWith(JSONArray())),
            ProblemKind.EmptyValue to "contributes.extraKeyAdditions[0].keys",
        )
        assertProblems(
            parse(documentWith(JSONArray().put("not-an-object"))),
            ProblemKind.WrongType to "contributes.extraKeyAdditions[0].keys[0]",
        )

        // Text keys follow the same rules as key-layout file keys.
        for (bad in listOf("", "   ", "x".repeat(65), "a\tb")) {
            assertProblems(
                parse(
                    documentWith(
                        JSONArray().put(JSONObject().put("type", "text").put("text", bad)),
                    ),
                ),
                ProblemKind.InvalidKey to "contributes.extraKeyAdditions[0].keys[0].text",
            )
        }
        manifest {
            getJSONObject("contributes").put(
                "extraKeyAdditions",
                JSONArray().put(
                    JSONObject()
                        .put("id", "ops")
                        .put("name", JSONObject().put("en", "Ops"))
                        .put("keys", JSONArray().put(JSONObject().put("type", "text").put("text", " ls -la "))),
                ),
            )
        }.let { m ->
            // Surrounding whitespace is trimmed away before the key is stored.
            val key = m.contributions.extraKeyAdditions.single().keys.single() as ExtraKeySpec.Text
            assertEquals("ls -la", key.text)
        }

        // Action keys need a label and/or an icon, and every type needs its payload.
        assertProblems(
            parse(
                documentWith(
                    JSONArray().put(JSONObject().put("type", "script").put("script", "s.sh")),
                ),
            ),
            ProblemKind.InvalidKey to "contributes.extraKeyAdditions[0].keys[0]",
        )
        assertProblems(
            parse(
                documentWith(
                    JSONArray().put(JSONObject().put("type", "page").put("page", "mirrors")),
                ),
            ),
            ProblemKind.InvalidKey to "contributes.extraKeyAdditions[0].keys[0]",
        )
        assertProblems(
            parse(
                documentWith(
                    JSONArray().put(JSONObject().put("type", "script").put("label", JSONObject().put("en", "X"))),
                ),
            ),
            ProblemKind.MissingField to "contributes.extraKeyAdditions[0].keys[0].script",
        )
        assertProblems(
            parse(
                documentWith(
                    JSONArray().put(JSONObject().put("text", "x")),
                ),
            ),
            ProblemKind.MissingField to "contributes.extraKeyAdditions[0].keys[0].type",
        )
        assertProblems(
            parse(
                documentWith(
                    JSONArray().put(JSONObject().put("type", "macro")),
                ),
            ),
            ProblemKind.UnknownValue to "contributes.extraKeyAdditions[0].keys[0].type",
        )
        // Page keys resolve against the same panel+page id namespace.
        assertProblems(
            parse(
                documentWith(
                    JSONArray().put(
                        JSONObject()
                            .put("type", "page")
                            .put("page", "missing")
                            .put("label", JSONObject().put("en", "X")),
                    ),
                ),
            ),
            ProblemKind.UnknownPanel to "contributes.extraKeyAdditions[0].keys[0].page",
        )
        // An unknown icon is rejected, and the key is then also invalid for having no
        // usable label or icon.
        val badIcon = documentWith(
            JSONArray().put(
                JSONObject()
                    .put("type", "script")
                    .put("script", "s.sh")
                    .put("icon", "not-an-icon"),
            ),
        )
        assertProblems(
            parse(badIcon),
            ProblemKind.UnknownValue to "contributes.extraKeyAdditions[0].keys[0].icon",
            ProblemKind.InvalidKey to "contributes.extraKeyAdditions[0].keys[0]",
        )
    }

    @Test
    fun textOnlyKeyAdditionsAreDataNotScripts() {
        val m = manifest {
            val contributes = getJSONObject("contributes")
            listOf("terminalActions", "panels", "infoRows", "runtimes", "backgroundTasks")
                .forEach { contributes.remove(it) }
            remove("capabilities")
            contributes.put(
                "extraKeyAdditions",
                JSONArray().put(
                    JSONObject()
                        .put("id", "ops")
                        .put("name", JSONObject().put("en", "Ops"))
                        .put("keys", JSONArray().put(JSONObject().put("type", "text").put("text", "ls"))),
                ),
            )
        }
        // A text-only addition changes no script reach: the plugin stays data-only.
        // It is still listed on its own line in the install dialog, apart from layouts.
        assertFalse(m.hasScriptContributions)
        assertTrue(m.dataOnly)
        assertEquals(
            listOf(ContributionKind.ColorScheme, ContributionKind.ExtraKeys, ContributionKind.ExtraKeyAddition),
            declaredChanges(m).ui,
        )
    }

    @Test
    fun terminalActionsTakeAnIconAndAKind() {
        val m = manifest {
            firstOf(this, "terminalActions").apply {
                put("icon", "speed")
                put("kind", "toggle")
                put("script", "scripts/measure.sh")
            }
        }
        val action = m.contributions.terminalActions[0]
        assertEquals(PluginIcon.Speed, action.icon)
        assertEquals(TerminalActionKind.Toggle, action.kind)
        assertEquals(TerminalActionKind.Action, m.contributions.terminalActions[1].kind)

        // A toggle flips state, so it must run a script — a panel cannot do that.
        val togglePanel = validManifest()
        firstOf(togglePanel, "terminalActions").apply {
            remove("script")
            put("panel", "mirrors")
            put("kind", "toggle")
        }
        assertProblems(
            parse(togglePanel),
            ProblemKind.InvalidToggle to "contributes.terminalActions[0]",
        )

        val badIcon = validManifest()
        firstOf(badIcon, "terminalActions").put("icon", "party-popper")
        assertProblems(
            parse(badIcon),
            ProblemKind.UnknownValue to "contributes.terminalActions[0].icon",
        )
        val badKind = validManifest()
        firstOf(badKind, "terminalActions").put("kind", "switch")
        assertProblems(
            parse(badKind),
            ProblemKind.UnknownValue to "contributes.terminalActions[0].kind",
        )
        manifest {
            firstOf(this, "terminalActions").put("kind", "action")
        }
    }

    private fun manifestWithPages(pageId: String = "dashboard"): JSONObject {
        val document = validManifest()
        document.getJSONObject("contributes").put(
            "pages",
            JSONArray().put(
                JSONObject()
                    .put("id", pageId)
                    .put("title", JSONObject().put("en", "Dashboard"))
                    .put("file", "pages/dashboard.json")
                    .put("script", "scripts/dashboard.sh")
                    .put("run", "session"),
            ),
        )
        return document
    }

    @Test
    fun pagesParseAndShareTheUiTargetNamespace() {
        val document = manifestWithPages()
        document.put("settings", "dashboard")
        val result = parse(document)
        check(result is ManifestResult.Success) { "expected a valid manifest, got $result" }
        val m = result.manifest
        val page = m.contributions.pages.single()
        assertEquals("pages/dashboard.json", page.file)
        assertEquals("scripts/dashboard.sh", page.script)
        assertEquals(PluginRunMode.Session, page.run)
        assertEquals("dashboard", m.settings)
        assertTrue(m.hasScriptContributions)
        assertTrue(ContributionKind.Page in declaredChanges(m).ui)
        assertNull(page.info)

        // `panel` references resolve against pages as well as panels.
        val toPage = manifestWithPages()
        firstOf(toPage, "terminalActions").apply {
            remove("script")
            put("panel", "dashboard")
        }
        val actionResult = parse(toPage)
        check(actionResult is ManifestResult.Success) { "expected Success, got $actionResult" }
        assertEquals("dashboard", actionResult.manifest.contributions.terminalActions[0].panel)
    }

    @Test
    fun pagesAndPanelsCarryAnOptionalInfoNote() {
        val document = manifestWithPages()
        firstOf(document, "pages").put("info", JSONObject().put("en", "Names come from each provider."))
        firstOf(document, "panels").put("info", JSONObject().put("en", "About this panel."))
        val result = parse(document)
        check(result is ManifestResult.Success) { "expected a valid manifest, got $result" }
        assertEquals("Names come from each provider.", result.manifest.contributions.pages.single().info?.resolve("en"))
        assertEquals("About this panel.", result.manifest.contributions.panels[0].info?.resolve("en"))

        // Present, it follows the text object rules: English is required.
        val noEnglish = manifestWithPages()
        firstOf(noEnglish, "pages").put("info", JSONObject().put("zh", "说明"))
        assertProblems(parse(noEnglish), ProblemKind.InvalidText to "contributes.pages[0].info.en")
    }

    @Test
    fun pageIdsCannotRepeatPanelIds() {
        val clash = manifestWithPages(pageId = "mirrors")
        assertProblems(
            parse(clash),
            ProblemKind.DuplicateId to "contributes.pages[0].id",
        )
    }

    @Test
    fun pagesValidateLikePanels() {
        val missingFile = manifestWithPages()
        firstOf(missingFile, "pages").remove("file")
        assertProblems(
            parse(missingFile),
            ProblemKind.MissingField to "contributes.pages[0].file",
        )
        val badPath = manifestWithPages()
        firstOf(badPath, "pages").put("script", "../escape.sh")
        assertProblems(
            parse(badPath),
            ProblemKind.InvalidPath to "contributes.pages[0].script",
        )
        val badRun = manifestWithPages()
        firstOf(badRun, "pages").put("run", "foreground")
        assertProblems(
            parse(badRun),
            ProblemKind.UnknownValue to "contributes.pages[0].run",
        )
        val duplicate = manifestWithPages()
        duplicate.getJSONObject("contributes").getJSONArray("pages").put(
            JSONObject(
                """{"id":"dashboard","title":{"en":"Again"},"file":"pages/again.json","script":"scripts/again.sh"}""",
            ),
        )
        assertProblems(
            parse(duplicate),
            ProblemKind.DuplicateId to "contributes.pages[1].id",
        )
    }

    @Test
    fun mcpToolsDeclareNameSchemaScriptAndPermission() {
        fun documentWith(tool: JSONObject): JSONObject {
            val document = validManifest()
            document.getJSONObject("contributes").put(
                "mcpTools",
                JSONArray().put(tool),
            )
            return document
        }
        fun toolJson(extra: JSONObject.() -> Unit = {}): JSONObject = JSONObject()
            .put("id", "check")
            .put("name", "check_mirror")
            .put("description", JSONObject().put("en", "Measures a mirror."))
            .put("inputSchema", JSONObject().put("type", "object"))
            .put("script", "scripts/mcp.sh")
            .put("permission", "operate")
            .apply(extra)

        val m = manifest {
            getJSONObject("contributes").put("mcpTools", JSONArray().put(toolJson()))
        }
        val tool = m.contributions.mcpTools.single()
        assertEquals("check", tool.id)
        assertEquals("check_mirror", tool.name)
        assertEquals(McpToolPermission.Operate, tool.permission)
        assertEquals("scripts/mcp.sh", tool.script)
        assertTrue(tool.inputSchema.contains("\"type\""))
        assertTrue(m.hasScriptContributions)

        // Every field is required; permission must name a known tier.
        assertProblems(
            parse(documentWith(toolJson { remove("permission") })),
            ProblemKind.MissingField to "contributes.mcpTools[0].permission",
        )
        assertProblems(
            parse(documentWith(toolJson { put("permission", "admin") })),
            ProblemKind.UnknownValue to "contributes.mcpTools[0].permission",
        )
        assertProblems(
            parse(documentWith(toolJson { put("name", "check mirror!") })),
            ProblemKind.InvalidId to "contributes.mcpTools[0].name",
        )
        assertProblems(
            parse(documentWith(toolJson { put("inputSchema", JSONArray()) })),
            ProblemKind.WrongType to "contributes.mcpTools[0].inputSchema",
        )
        assertProblems(
            parse(documentWith(toolJson { remove("inputSchema") })),
            ProblemKind.MissingField to "contributes.mcpTools[0].inputSchema",
        )
        assertProblems(
            parse(documentWith(toolJson { put("script", "../mcp.sh") })),
            ProblemKind.InvalidPath to "contributes.mcpTools[0].script",
        )
    }

    @Test
    fun modifyEnvironmentIsASeparateFlag() {
        val m = manifest {
            put("capabilities", JSONArray().put("network").put("modify-environment"))
        }
        assertTrue(m.modifyEnvironment)
        // It is not a PluginCapability: the set only carries the three reaches.
        assertEquals(setOf(PluginCapability.Network), m.capabilities)
        assertTrue(PluginExecChange.ModifyEnvironment in declaredChanges(m).exec)

        val changes = capabilityChanges(manifest { remove("capabilities") }, m)
        assertTrue(changes.addedModifyEnvironment)
        assertFalse(capabilityChanges(m, m).addedModifyEnvironment)

        val unknown = validManifest()
        unknown.put("capabilities", JSONArray().put("modify_environment"))
        assertProblems(
            parse(unknown),
            ProblemKind.UnknownValue to "capabilities[0]",
        )
    }
}
