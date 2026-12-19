package dev.zerotermux.plugins.region

import dev.zerotermux.plugins.BackgroundTaskContribution
import dev.zerotermux.plugins.ColorSchemeContribution
import dev.zerotermux.plugins.EnvironmentActionContribution
import dev.zerotermux.plugins.ExportedOperation
import dev.zerotermux.plugins.ExtraKeyAdditionContribution
import dev.zerotermux.plugins.ExtraKeySpec
import dev.zerotermux.plugins.ExtraKeysContribution
import dev.zerotermux.plugins.InfoRowContribution
import dev.zerotermux.plugins.LocalizedText
import dev.zerotermux.plugins.McpToolContribution
import dev.zerotermux.plugins.McpToolPermission
import dev.zerotermux.plugins.OnBootContribution
import dev.zerotermux.plugins.PageContribution
import dev.zerotermux.plugins.PanelContribution
import dev.zerotermux.plugins.PluginCapability
import dev.zerotermux.plugins.PluginContributions
import dev.zerotermux.plugins.PluginHookEvent
import dev.zerotermux.plugins.PluginManifest
import dev.zerotermux.plugins.PluginRequires
import dev.zerotermux.plugins.PluginRunMode
import dev.zerotermux.plugins.RuntimeContribution
import dev.zerotermux.plugins.SecretContribution
import dev.zerotermux.plugins.ServiceContribution
import dev.zerotermux.plugins.ShortcutContribution
import dev.zerotermux.plugins.TerminalActionContribution
import dev.zerotermux.plugins.TerminalActionKind
import dev.zerotermux.plugins.TerminalStatusContribution
import dev.zerotermux.plugins.deps.PluginDependency
import dev.zerotermux.plugins.host.HostCapability
import dev.zerotermux.plugins.region.RegionBehavior.ModifyResult
import dev.zerotermux.plugins.region.RegionBehavior.Observe
import dev.zerotermux.plugins.region.RegionBehavior.Replace
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The schema 2 translation table, key by key: what each contribution becomes, the
 * declarations that come out, and that the catalog accepts them.
 */
class Schema2TranslationTest {

    private fun text(en: String) = LocalizedText(mapOf("en" to en))

    private fun manifest(
        contributions: PluginContributions = PluginContributions(),
        settings: String? = null,
        dependencies: List<PluginDependency> = emptyList(),
        exports: List<ExportedOperation> = emptyList(),
        capabilities: Set<PluginCapability> = emptySet(),
        modifyEnvironment: Boolean = false,
        hostCapabilities: Set<HostCapability> = emptySet(),
    ) = PluginManifest(
        id = "dev.example.translated",
        version = "1.0.0",
        minAppVersion = 1,
        name = text("Translated"),
        summary = text("Summary"),
        description = text("Description"),
        developer = "Example",
        license = "Apache-2.0",
        sourceUrl = "https://example.com/source",
        environments = null,
        capabilities = capabilities,
        modifyEnvironment = modifyEnvironment,
        hostCapabilities = hostCapabilities,
        dependencies = dependencies,
        exports = exports,
        requires = PluginRequires(),
        contributions = contributions,
        settings = settings,
    )

    private fun translate(contributions: PluginContributions): Schema2Translation = translate(manifest(contributions))

    private fun translate(manifest: PluginManifest): Schema2Translation {
        val translation = translateSchema2(manifest)
        assertEquals(
            "the catalog refuses the translation",
            emptyList<RegionDeclarationIssue>(),
            RegionContracts.catalog.issuesWith(translation.declarations),
        )
        return translation
    }

    private fun region(contract: RegionContract, behavior: RegionBehavior) =
        Schema2Use.Region(contract.id, behavior)

    private fun declaration(contract: RegionContract, may: Set<RegionBehavior>, vararg paths: String) =
        RegionDeclaration(contract.id, may, RegionOrder.Normal, RegionSource.Schema2(paths.toList()))

    @Test
    fun `a plugin without contributions takes part in nothing`() {
        val translation = translate(PluginContributions())
        assertEquals(emptyList<Schema2Part>(), translation.parts)
        assertEquals(emptyList<RegionDeclaration>(), translation.declarations)
        assertEquals("plugin dev.example.translated\n", translation.describe())
    }

    @Test
    fun `color schemes supply the terminal color scheme surface`() {
        val translation = translate(
            PluginContributions(
                colorSchemes = listOf(
                    ColorSchemeContribution("dark", text("Dark"), file = "colors/dark.json"),
                    ColorSchemeContribution("live", text("Live"), file = null, script = "scripts/scheme.sh"),
                ),
            ),
        )
        val supply = region(RegionContracts.TerminalColorScheme, ModifyResult)
        assertEquals(
            listOf(
                Schema2Part(Schema2Key.ColorSchemes, "dark", supply, runsScript = false),
                Schema2Part(Schema2Key.ColorSchemes, "live", supply, runsScript = true),
            ),
            translation.parts,
        )
        assertEquals(
            listOf(
                declaration(
                    RegionContracts.TerminalColorScheme,
                    setOf(ModifyResult),
                    "colorSchemes.dark",
                    "colorSchemes.live",
                ),
            ),
            translation.declarations,
        )
        assertEquals(
            """
            plugin dev.example.translated
            region terminal.colorScheme@1 may modify-result
              colorSchemes.dark modify-result
              colorSchemes.live modify-result script

            """.trimIndent(),
            translation.describe(),
        )
    }

    @Test
    fun `key layouts supply the terminal keys surface`() {
        val translation = translate(
            PluginContributions(
                extraKeys = listOf(
                    ExtraKeysContribution("fixed", text("Fixed"), file = "keys/fixed.json"),
                    ExtraKeysContribution("live", text("Live"), file = null, script = "scripts/keys.sh"),
                ),
            ),
        )
        val supply = region(RegionContracts.TerminalKeys, ModifyResult)
        assertEquals(
            listOf(
                Schema2Part(Schema2Key.ExtraKeys, "fixed", supply, runsScript = false),
                Schema2Part(Schema2Key.ExtraKeys, "live", supply, runsScript = true),
            ),
            translation.parts,
        )
        assertEquals(
            listOf(declaration(RegionContracts.TerminalKeys, setOf(ModifyResult), "extraKeys.fixed", "extraKeys.live")),
            translation.declarations,
        )
    }

    @Test
    fun `added keys supply the terminal keys surface beside the layouts`() {
        val translation = translate(
            PluginContributions(
                extraKeys = listOf(ExtraKeysContribution("fixed", text("Fixed"), file = "keys/fixed.json")),
                extraKeyAdditions = listOf(
                    ExtraKeyAdditionContribution("typed", text("Typed"), listOf(ExtraKeySpec.Text("ls"))),
                    ExtraKeyAdditionContribution(
                        "pages",
                        text("Pages"),
                        listOf(ExtraKeySpec.Page("dashboard", label = null, icon = null)),
                    ),
                    ExtraKeyAdditionContribution(
                        "ops",
                        text("Ops"),
                        listOf(
                            ExtraKeySpec.Text("ls"),
                            ExtraKeySpec.Script("scripts/key.sh", label = null, icon = null),
                        ),
                    ),
                ),
            ),
        )
        val supply = region(RegionContracts.TerminalKeys, ModifyResult)
        assertEquals(
            listOf(
                Schema2Part(Schema2Key.ExtraKeys, "fixed", supply, runsScript = false),
                Schema2Part(Schema2Key.ExtraKeyAdditions, "typed", supply, runsScript = false),
                // The page it opens runs the script, as that page's own part.
                Schema2Part(Schema2Key.ExtraKeyAdditions, "pages", supply, runsScript = false),
                Schema2Part(Schema2Key.ExtraKeyAdditions, "ops", supply, runsScript = true),
            ),
            translation.parts,
        )
        assertEquals(
            listOf(
                declaration(
                    RegionContracts.TerminalKeys,
                    setOf(ModifyResult),
                    "extraKeys.fixed",
                    "extraKeyAdditions.typed",
                    "extraKeyAdditions.pages",
                    "extraKeyAdditions.ops",
                ),
            ),
            translation.declarations,
        )
    }

    @Test
    fun `terminal actions supply the More menu`() {
        val translation = translate(
            PluginContributions(
                terminalActions = listOf(
                    TerminalActionContribution(
                        "flag",
                        text("Flag"),
                        script = "scripts/flag.sh",
                        panel = null,
                        kind = TerminalActionKind.Toggle,
                    ),
                    TerminalActionContribution(
                        "here",
                        text("Here"),
                        script = "scripts/here.sh",
                        panel = null,
                        run = PluginRunMode.Session,
                    ),
                    TerminalActionContribution("open", text("Open"), script = null, panel = "dashboard"),
                ),
            ),
        )
        val supply = region(RegionContracts.TerminalMenu, ModifyResult)
        assertEquals(
            listOf(
                Schema2Part(Schema2Key.TerminalActions, "flag", supply, runsScript = true),
                Schema2Part(Schema2Key.TerminalActions, "here", supply, runsScript = true),
                Schema2Part(Schema2Key.TerminalActions, "open", supply, runsScript = false),
            ),
            translation.parts,
        )
        assertEquals(
            listOf(
                declaration(
                    RegionContracts.TerminalMenu,
                    setOf(ModifyResult),
                    "terminalActions.flag",
                    "terminalActions.here",
                    "terminalActions.open",
                ),
            ),
            translation.declarations,
        )
    }


    @Test
    fun `environment actions supply the environment details surface`() {
        val translation = translate(
            PluginContributions(
                environmentActions = listOf(
                    EnvironmentActionContribution("rename", text("Rename"), script = "scripts/rename.sh", panel = null),
                    EnvironmentActionContribution("form", text("Form"), script = null, panel = "form-panel"),
                ),
            ),
        )
        val supply = region(RegionContracts.EnvironmentDetails, ModifyResult)
        assertEquals(
            listOf(
                Schema2Part(Schema2Key.EnvironmentActions, "rename", supply, runsScript = true),
                Schema2Part(Schema2Key.EnvironmentActions, "form", supply, runsScript = false),
            ),
            translation.parts,
        )
        assertEquals(
            listOf(
                declaration(
                    RegionContracts.EnvironmentDetails,
                    setOf(ModifyResult),
                    "environmentActions.rename",
                    "environmentActions.form",
                ),
            ),
            translation.declarations,
        )
    }

    @Test
    fun `panels are the plugin's own interface`() {
        val translation = translate(
            PluginContributions(
                panels = listOf(
                    PanelContribution("form-panel", text("Form"), schema = "panels/form.json", script = "scripts/form.sh"),
                    PanelContribution("list-panel", text("List"), schema = "panels/list.json", script = "scripts/list.sh"),
                ),
            ),
        )
        val own = Schema2Use.Facility(Schema2Facility.PluginInterface)
        assertEquals(
            listOf(
                Schema2Part(Schema2Key.Panels, "form-panel", own, runsScript = true),
                Schema2Part(Schema2Key.Panels, "list-panel", own, runsScript = true),
            ),
            translation.parts,
        )
        assertEquals(emptyList<RegionDeclaration>(), translation.declarations)
        assertEquals(
            """
            plugin dev.example.translated
            facility plugin-interface
              panels.form-panel script
              panels.list-panel script

            """.trimIndent(),
            translation.describe(),
        )
    }


    @Test
    fun `pages are the plugin's own interface after its panels`() {
        val translation = translate(
            PluginContributions(
                panels = listOf(
                    PanelContribution("form-panel", text("Form"), schema = "panels/form.json", script = "scripts/form.sh"),
                ),
                pages = listOf(
                    PageContribution("dashboard", text("Dashboard"), file = "pages/dashboard.json", script = "scripts/dash.sh"),
                ),
            ),
        )
        val own = Schema2Use.Facility(Schema2Facility.PluginInterface)
        assertEquals(
            listOf(
                Schema2Part(Schema2Key.Panels, "form-panel", own, runsScript = true),
                Schema2Part(Schema2Key.Pages, "dashboard", own, runsScript = true),
            ),
            translation.parts,
        )
        assertEquals(emptyList<RegionDeclaration>(), translation.declarations)
    }


    @Test
    fun `info rows supply the environment details surface after the actions`() {
        val translation = translate(
            PluginContributions(
                environmentActions = listOf(
                    EnvironmentActionContribution("rename", text("Rename"), script = "scripts/rename.sh", panel = null),
                ),
                infoRows = listOf(InfoRowContribution("state", text("State"), "scripts/info.sh")),
            ),
        )
        val supply = region(RegionContracts.EnvironmentDetails, ModifyResult)
        assertEquals(
            listOf(
                Schema2Part(Schema2Key.EnvironmentActions, "rename", supply, runsScript = true),
                Schema2Part(Schema2Key.InfoRows, "state", supply, runsScript = true),
            ),
            translation.parts,
        )
        assertEquals(
            listOf(
                declaration(
                    RegionContracts.EnvironmentDetails,
                    setOf(ModifyResult),
                    "environmentActions.rename",
                    "infoRows.state",
                ),
            ),
            translation.declarations,
        )
    }


    @Test
    fun `runtimes replace the start and stop of their own environments`() {
        val translation = translate(
            PluginContributions(
                runtimes = listOf(
                    RuntimeContribution("fake", text("Fake"), "rt/create.sh", "rt/start.sh", "rt/stop.sh", "rt/status.sh"),
                ),
            ),
        )
        assertEquals(
            listOf(
                Schema2Part(Schema2Key.Runtimes, "fake", region(RegionContracts.EnvironmentStart, Replace), runsScript = true),
                Schema2Part(Schema2Key.Runtimes, "fake", region(RegionContracts.EnvironmentStop, Replace), runsScript = true),
            ),
            translation.parts,
        )
        assertEquals(
            listOf(
                declaration(RegionContracts.EnvironmentStart, setOf(Replace), "runtimes.fake"),
                declaration(RegionContracts.EnvironmentStop, setOf(Replace), "runtimes.fake"),
            ),
            translation.declarations,
        )
        assertTrue(
            RegionInvariant.ReplaceOwnRuntimeOnly in RegionContracts.EnvironmentStart.invariants &&
                RegionInvariant.ReplaceOwnRuntimeOnly in RegionContracts.EnvironmentStop.invariants,
        )
    }


    @Test
    fun `background tasks are scheduled tasks`() {
        val translation = translate(
            PluginContributions(
                backgroundTasks = listOf(BackgroundTaskContribution("tick", text("Tick"), "scripts/task.sh", 15)),
            ),
        )
        assertEquals(
            listOf(
                Schema2Part(
                    Schema2Key.BackgroundTasks,
                    "tick",
                    Schema2Use.Facility(Schema2Facility.ScheduledTask),
                    runsScript = true,
                ),
            ),
            translation.parts,
        )
        assertEquals(emptyList<RegionDeclaration>(), translation.declarations)
    }


    @Test
    fun `services run with their environment`() {
        val translation = translate(
            PluginContributions(services = listOf(ServiceContribution("web", text("Web"), "scripts/web.sh"))),
        )
        assertEquals(
            listOf(
                Schema2Part(Schema2Key.Services, "web", Schema2Use.Facility(Schema2Facility.EnvironmentService), true),
            ),
            translation.parts,
        )
        assertEquals(emptyList<RegionDeclaration>(), translation.declarations)
    }


    @Test
    fun `mcp tools are offered through the MCP service`() {
        val translation = translate(
            PluginContributions(
                mcpTools = listOf(
                    McpToolContribution(
                        "echo",
                        "echo_text",
                        text("Echoes."),
                        inputSchema = "{}",
                        script = "scripts/mcp.sh",
                        permission = McpToolPermission.Read,
                    ),
                ),
            ),
        )
        assertEquals(
            listOf(Schema2Part(Schema2Key.McpTools, "echo", Schema2Use.Facility(Schema2Facility.McpTool), true)),
            translation.parts,
        )
        assertEquals(emptyList<RegionDeclaration>(), translation.declarations)
    }


    @Test
    fun `hooks observe their region innermost, before or after the host's implementation`() {
        val translation = translate(
            PluginContributions(
                runtimes = listOf(
                    RuntimeContribution("fake", text("Fake"), "rt/create.sh", "rt/start.sh", "rt/stop.sh", "rt/status.sh"),
                ),
                hooks = PluginHookEvent.entries.associateWith { "scripts/hook.sh" },
            ),
        )
        fun hook(event: PluginHookEvent, contract: RegionContract, moment: Schema2HookMoment) =
            Schema2Part(Schema2Key.Hooks, event.wireName, Schema2Use.Region(contract.id, Observe, moment), true)
        assertEquals(
            listOf(
                hook(PluginHookEvent.EnvironmentCreated, RegionContracts.EnvironmentCreate, Schema2HookMoment.After),
                hook(PluginHookEvent.EnvironmentBeforeStart, RegionContracts.EnvironmentStart, Schema2HookMoment.Before),
                hook(PluginHookEvent.EnvironmentStarted, RegionContracts.EnvironmentStart, Schema2HookMoment.After),
                hook(PluginHookEvent.EnvironmentBeforeStop, RegionContracts.EnvironmentStop, Schema2HookMoment.Before),
                hook(PluginHookEvent.SessionOpened, RegionContracts.SessionOpen, Schema2HookMoment.After),
            ),
            translation.parts.filter { it.key == Schema2Key.Hooks },
        )
        assertEquals(
            listOf(
                declaration(RegionContracts.EnvironmentCreate, setOf(Observe), "hooks.environment.created"),
                declaration(
                    RegionContracts.EnvironmentStart,
                    setOf(Replace, Observe),
                    "runtimes.fake",
                    "hooks.environment.beforeStart",
                    "hooks.environment.started",
                ),
                declaration(RegionContracts.EnvironmentStop, setOf(Replace, Observe), "runtimes.fake", "hooks.environment.beforeStop"),
                declaration(RegionContracts.SessionOpen, setOf(Observe), "hooks.session.opened"),
            ),
            translation.declarations,
        )
        assertEquals(
            """
            plugin dev.example.translated
            region environment.create@1 may observe
              hooks.environment.created observe after script
            region environment.start@1 may observe replace
              runtimes.fake replace script
              hooks.environment.beforeStart observe before script
              hooks.environment.started observe after script
            region environment.stop@1 may observe replace
              runtimes.fake replace script
              hooks.environment.beforeStop observe before script
            region session.open@1 may observe
              hooks.session.opened observe after script

            """.trimIndent(),
            translation.describe(),
        )
        PluginHookEvent.entries.forEach { event ->
            val use = event.observes()
            assertEquals(event, schema2Hook(use.region, checkNotNull(use.moment)))
            assertEquals("hooks.${event.wireName}", event.schema2Path)
        }
        assertEquals(null, schema2Hook(RegionContracts.EnvironmentStop.id, Schema2HookMoment.After))
    }


    @Test
    fun `shortcuts supply home entries and launcher entries`() {
        val translation = translate(
            PluginContributions(shortcuts = listOf(ShortcutContribution("quick", text("Quick"), target = "dashboard"))),
        )
        assertEquals(
            listOf(
                Schema2Part(Schema2Key.Shortcuts, "quick", region(RegionContracts.HomeEntries, ModifyResult), false),
                Schema2Part(Schema2Key.Shortcuts, "quick", Schema2Use.Facility(Schema2Facility.LauncherEntry), false),
            ),
            translation.parts,
        )
        assertEquals(
            listOf(declaration(RegionContracts.HomeEntries, setOf(ModifyResult), "shortcuts.quick")),
            translation.declarations,
        )
    }


    @Test
    fun `boot scripts are boot entries`() {
        val translation = translate(
            PluginContributions(onBoot = listOf(OnBootContribution("warm", title = null, script = "scripts/boot.sh"))),
        )
        assertEquals(
            listOf(Schema2Part(Schema2Key.OnBoot, "warm", Schema2Use.Facility(Schema2Facility.BootEntry), true)),
            translation.parts,
        )
        assertEquals(emptyList<RegionDeclaration>(), translation.declarations)
    }


    @Test
    fun `secrets are sealed secrets named by their name`() {
        val translation = translate(
            PluginContributions(secrets = listOf(SecretContribution("api_key", text("API key")))),
        )
        assertEquals(
            listOf(Schema2Part(Schema2Key.Secrets, "api_key", Schema2Use.Facility(Schema2Facility.Secret), false)),
            translation.parts,
        )
        assertEquals(emptyList<RegionDeclaration>(), translation.declarations)
    }


    @Test
    fun `the terminal status script supplies the status surface`() {
        val translation = translate(
            PluginContributions(terminalStatus = TerminalStatusContribution("scripts/status.sh")),
        )
        assertEquals(
            listOf(Schema2Part(Schema2Key.TerminalStatus, null, region(RegionContracts.TerminalStatus, ModifyResult), true)),
            translation.parts,
        )
        assertEquals(
            listOf(declaration(RegionContracts.TerminalStatus, setOf(ModifyResult), "terminalStatus")),
            translation.declarations,
        )
    }

    @Test
    fun `top-level fields keep their reach and capabilities keep their names`() {
        val translation = translate(
            manifest(
                contributions = PluginContributions(
                    pages = listOf(PageContribution("prefs", text("Prefs"), file = "pages/prefs.json", script = "scripts/prefs.sh")),
                ),
                settings = "prefs",
                dependencies = listOf(PluginDependency("dev.example.base", "1.0.0")),
                exports = listOf(ExportedOperation("ping", "scripts/ping.sh")),
                capabilities = setOf(PluginCapability.Background, PluginCapability.Network),
                modifyEnvironment = true,
                hostCapabilities = setOf(HostCapability.Vibrate, HostCapability.Notify),
            ),
        )
        assertEquals(
            listOf(
                Schema2Part(Schema2Key.Pages, "prefs", Schema2Use.Facility(Schema2Facility.PluginInterface), true),
                Schema2Part(Schema2Key.Settings, null, region(RegionContracts.PluginSettings, ModifyResult), false),
                Schema2Part(Schema2Key.Settings, null, region(RegionContracts.SettingsEntries, ModifyResult), false),
                Schema2Part(
                    Schema2Key.Dependencies,
                    "dev.example.base",
                    Schema2Use.Facility(Schema2Facility.Dependency),
                    false,
                ),
                Schema2Part(Schema2Key.Exports, "ping", Schema2Use.Facility(Schema2Facility.ExportedOperation), true),
            ),
            translation.parts,
        )
        assertEquals(
            """
            plugin dev.example.translated
            region plugin.settings@1 may modify-result
              settings modify-result
            region settings.entries@1 may modify-result
              settings modify-result
            facility plugin-interface
              pages.prefs script
            facility dependency
              dependencies.dev.example.base
            facility exported-operation
              exports.ping script
            capability network
            capability background
            capability modify-environment
            host-capability notify
            host-capability vibrate

            """.trimIndent(),
            translation.describe(),
        )
    }
}
