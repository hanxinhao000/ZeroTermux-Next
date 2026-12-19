package dev.zerotermux.plugins.entry

import dev.zerotermux.environment.Distribution
import dev.zerotermux.environment.EnvironmentStatus
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.OsReleaseInfo
import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.environment.RuntimeProfile
import dev.zerotermux.plugins.EnvironmentActionContribution
import dev.zerotermux.plugins.InstalledPlugin
import dev.zerotermux.plugins.LocalizedText
import dev.zerotermux.plugins.OnBootContribution
import dev.zerotermux.plugins.PageContribution
import dev.zerotermux.plugins.PanelContribution
import dev.zerotermux.plugins.PluginCapability
import dev.zerotermux.plugins.PluginContributions
import dev.zerotermux.plugins.PluginManifest
import dev.zerotermux.plugins.PluginRequires
import dev.zerotermux.plugins.PluginRunMode
import dev.zerotermux.plugins.ShortcutContribution
import dev.zerotermux.plugins.TerminalActionContribution
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PluginEntryPlanTest {

    // -- fixtures ------------------------------------------------------------

    private fun text(value: String) = LocalizedText(mapOf("en" to value))

    private fun terminalAction(
        id: String,
        script: String? = "scripts/$id.sh",
        panel: String? = null,
        run: PluginRunMode = PluginRunMode.Background,
    ) = TerminalActionContribution(id = id, title = text(id), script = script, panel = panel, run = run)

    private fun environmentAction(
        id: String,
        script: String? = "scripts/$id.sh",
        panel: String? = null,
        run: PluginRunMode? = null,
    ) = EnvironmentActionContribution(id = id, title = text(id), script = script, panel = panel, run = run)

    private fun panel(id: String) = PanelContribution(
        id = id, title = text(id), schema = "schema/$id.json", script = "scripts/$id.sh",
    )

    private fun page(id: String) = PageContribution(
        id = id, title = text(id), file = "pages/$id.json", script = "scripts/$id.sh",
    )

    private fun shortcut(id: String, target: String, title: String = id) =
        ShortcutContribution(id = id, title = text(title), target = target)

    private fun bootContribution(id: String, script: String = "scripts/$id.sh", title: String? = null) =
        OnBootContribution(id = id, title = title?.let(::text), script = script)

    private fun plugin(
        id: String = "a.dev.one",
        enabled: Boolean = true,
        environments: Set<Long>? = null,
        capabilities: Set<PluginCapability> = emptySet(),
        declaredEnvironments: Set<String>? = null,
        requires: PluginRequires = PluginRequires(),
        terminalActions: List<TerminalActionContribution> = emptyList(),
        environmentActions: List<EnvironmentActionContribution> = emptyList(),
        panels: List<PanelContribution> = emptyList(),
        pages: List<PageContribution> = emptyList(),
        shortcuts: List<ShortcutContribution> = emptyList(),
        onBoot: List<OnBootContribution> = emptyList(),
    ) = InstalledPlugin(
        manifest = PluginManifest(
            id = id,
            version = "1.0.0",
            minAppVersion = 1,
            name = text(id),
            summary = text(""),
            description = text(""),
            developer = "dev",
            license = "MIT",
            sourceUrl = "https://example.com",
            environments = declaredEnvironments,
            capabilities = capabilities,
            requires = requires,
            contributions = PluginContributions(
                terminalActions = terminalActions,
                environmentActions = environmentActions,
                panels = panels,
                pages = pages,
                shortcuts = shortcuts,
                onBoot = onBoot,
            ),
        ),
        previousVersion = null,
        enabled = enabled,
        environments = environments,
    )

    private fun env(
        id: Long = 10L,
        distribution: Distribution = Distribution.Debian,
        runtime: RuntimeKind = RuntimeKind.PRoot,
        osRelease: OsReleaseInfo? = OsReleaseInfo(id = "debian"),
    ) = LinuxEnvironment(
        id = id,
        distribution = distribution,
        runtime = runtime,
        storageBytes = null,
        status = EnvironmentStatus.Stopped,
        osRelease = osRelease,
    )

    private val canHost: (LinuxEnvironment) -> Boolean = { true }
    private val noProfile: (LinuxEnvironment) -> RuntimeProfile? = { null }

    private fun resolve(
        target: PluginEntryTarget,
        plugins: List<InstalledPlugin>,
        environments: List<LinuxEnvironment>,
        hostScripts: (LinuxEnvironment) -> Boolean = canHost,
        profileFor: (LinuxEnvironment) -> RuntimeProfile? = noProfile,
    ) = PluginEntryPlan.resolve(target, plugins, environments, hostScripts, profileFor)

    private fun reasonOf(
        target: PluginEntryTarget,
        plugins: List<InstalledPlugin>,
        environments: List<LinuxEnvironment>,
        hostScripts: (LinuxEnvironment) -> Boolean = canHost,
        profileFor: (LinuxEnvironment) -> RuntimeProfile? = noProfile,
    ) = (resolve(target, plugins, environments, hostScripts, profileFor)
        as PluginEntryResolution.Invalid).reason

    private val actionTarget = PluginEntryTarget.TerminalAction("a.dev.one", 10L, "refresh")
    private val pluginWithAction = plugin(terminalActions = listOf(terminalAction("refresh")))

    // -- resolve: invalid reasons --------------------------------------------

    @Test
    fun `missing plugin is PluginMissing`() {
        assertEquals(
            PluginEntryInvalidReason.PluginMissing,
            reasonOf(actionTarget, plugins = emptyList(), environments = listOf(env())),
        )
    }

    @Test
    fun `disabled plugin is PluginDisabled`() {
        val off = plugin(enabled = false, terminalActions = listOf(terminalAction("refresh")))
        assertEquals(
            PluginEntryInvalidReason.PluginDisabled,
            reasonOf(actionTarget, listOf(off), listOf(env())),
        )
    }

    @Test
    fun `deleted environment is EnvironmentMissing`() {
        assertEquals(
            PluginEntryInvalidReason.EnvironmentMissing,
            reasonOf(actionTarget, listOf(pluginWithAction), emptyList()),
        )
        assertEquals(
            PluginEntryInvalidReason.EnvironmentMissing,
            reasonOf(
                PluginEntryTarget.TerminalAction("a.dev.one", 99L, "refresh"),
                listOf(pluginWithAction), listOf(env()),
            ),
        )
    }

    @Test
    fun `removed contribution is TargetMissing`() {
        val other = plugin(terminalActions = listOf(terminalAction("other")))
        assertEquals(
            PluginEntryInvalidReason.TargetMissing,
            reasonOf(actionTarget, listOf(other), listOf(env())),
        )
    }

    @Test
    fun `action with neither script nor panel is TargetMissing`() {
        val hollow = plugin(terminalActions = listOf(terminalAction("refresh", script = null)))
        assertEquals(
            PluginEntryInvalidReason.TargetMissing,
            reasonOf(actionTarget, listOf(hollow), listOf(env())),
        )
    }

    @Test
    fun `dangling panel alone is TargetMissing but a script still runs`() {
        val dangling = plugin(
            terminalActions = listOf(terminalAction("refresh", script = null, panel = "gone")),
        )
        assertEquals(
            PluginEntryInvalidReason.TargetMissing,
            reasonOf(actionTarget, listOf(dangling), listOf(env())),
        )
        val scriptPlus = plugin(
            terminalActions = listOf(terminalAction("refresh", panel = "gone")),
        )
        val resolution = resolve(actionTarget, listOf(scriptPlus), listOf(env()))
        val launch = (resolution as PluginEntryResolution.Ready).launch as PluginEntryLaunch.Action
        assertEquals(null, launch.panel)
        assertEquals("scripts/refresh.sh", launch.script)
    }

    @Test
    fun `environment outside the user's scope is EnvironmentUnsupported`() {
        val scoped = plugin(
            environments = setOf(99L),
            terminalActions = listOf(terminalAction("refresh")),
        )
        assertEquals(
            PluginEntryInvalidReason.EnvironmentUnsupported,
            reasonOf(actionTarget, listOf(scoped), listOf(env())),
        )
    }

    @Test
    fun `manifest environments words gate the environment`() {
        val gated = plugin(
            declaredEnvironments = setOf("ubuntu"),
            terminalActions = listOf(terminalAction("refresh")),
        )
        assertEquals(
            PluginEntryInvalidReason.EnvironmentUnsupported,
            reasonOf(actionTarget, listOf(gated), listOf(env())),
        )
        val matching = plugin(
            declaredEnvironments = setOf("debian"),
            terminalActions = listOf(terminalAction("refresh")),
        )
        assertTrue(
            resolve(actionTarget, listOf(matching), listOf(env()))
                is PluginEntryResolution.Ready,
        )
    }

    @Test
    fun `requires root fails where scripts do not run as root`() {
        val rooted = plugin(
            requires = PluginRequires(root = true),
            terminalActions = listOf(terminalAction("refresh")),
        )
        val nonRootProfile = RuntimeProfile("p1", RuntimeKind.PRoot, name = null, fakeRoot = false)
        assertEquals(
            PluginEntryInvalidReason.EnvironmentUnsupported,
            reasonOf(
                actionTarget, listOf(rooted), listOf(env()),
                profileFor = { nonRootProfile },
            ),
        )
        assertTrue(
            resolve(actionTarget, listOf(rooted), listOf(env()))
                is PluginEntryResolution.Ready,
        )
    }

    @Test
    fun `runtime that cannot host scripts is EnvironmentUnsupported`() {
        assertEquals(
            PluginEntryInvalidReason.EnvironmentUnsupported,
            reasonOf(
                actionTarget, listOf(pluginWithAction), listOf(env()),
                hostScripts = { false },
            ),
        )
    }

    // -- resolve: ready launches ----------------------------------------------

    @Test
    fun `terminal action resolves with its panel and run mode`() {
        val p = plugin(
            terminalActions = listOf(
                terminalAction("refresh", panel = "dash", run = PluginRunMode.Session),
            ),
            panels = listOf(panel("dash")),
        )
        val launch = (resolve(actionTarget, listOf(p), listOf(env()))
            as PluginEntryResolution.Ready).launch as PluginEntryLaunch.Action
        assertEquals(PluginEntryMenu.Terminal, launch.menu)
        assertEquals("dash", launch.panel?.id)
        assertEquals(PluginRunMode.Session, launch.run)
        assertEquals("refresh", launch.actionId)
    }

    @Test
    fun `environment action defaults a null run mode to background`() {
        val target = PluginEntryTarget.EnvironmentAction("a.dev.one", 10L, "clean")
        val p = plugin(environmentActions = listOf(environmentAction("clean")))
        val launch = (resolve(target, listOf(p), listOf(env()))
            as PluginEntryResolution.Ready).launch as PluginEntryLaunch.Action
        assertEquals(PluginEntryMenu.Environment, launch.menu)
        assertEquals(PluginRunMode.Background, launch.run)
    }

    @Test
    fun `panel target resolves to its contribution`() {
        val target = PluginEntryTarget.Panel("a.dev.one", 10L, "dash")
        val p = plugin(panels = listOf(panel("dash")))
        val launch = (resolve(target, listOf(p), listOf(env()))
            as PluginEntryResolution.Ready).launch as PluginEntryLaunch.Panel
        assertEquals("dash", launch.panel.id)
        assertEquals("dash", launch.title.resolve("en"))
    }

    @Test
    fun `boot target resolves its onBoot contribution without needing background`() {
        val target = PluginEntryTarget.Boot("a.dev.one", 10L, "daily-sync")
        val p = plugin(onBoot = listOf(bootContribution("daily-sync", script = "scripts/boot.sh")))
        val launch = (resolve(target, listOf(p), listOf(env()))
            as PluginEntryResolution.Ready).launch as PluginEntryLaunch.Boot
        assertEquals("scripts/boot.sh", launch.script)
        assertEquals("a.dev.one", launch.title.resolve("en")) // no contribution title: plugin name
    }

    @Test
    fun `boot target uses the contribution title when it has one`() {
        val target = PluginEntryTarget.Boot("a.dev.one", 10L, "daily-sync")
        val p = plugin(
            onBoot = listOf(bootContribution("daily-sync", title = "Daily sync")),
        )
        val launch = (resolve(target, listOf(p), listOf(env()))
            as PluginEntryResolution.Ready).launch as PluginEntryLaunch.Boot
        assertEquals("Daily sync", launch.title.resolve("en"))
    }

    @Test
    fun `boot target naming no declared contribution is TargetMissing`() {
        val p = plugin(onBoot = listOf(bootContribution("daily-sync")))
        listOf("ghost", "  ", "scripts/boot.sh").forEach { id ->
            val target = PluginEntryTarget.Boot("a.dev.one", 10L, id)
            assertEquals(
                PluginEntryInvalidReason.TargetMissing,
                reasonOf(target, listOf(p), listOf(env())),
            )
        }
    }

    // -- offered ---------------------------------------------------------------

    @Test
    fun `offered lists every shortcut-declared runnable contribution per environment`() {
        val p = plugin(
            terminalActions = listOf(terminalAction("refresh")),
            environmentActions = listOf(environmentAction("clean")),
            panels = listOf(panel("dash")),
            shortcuts = listOf(
                shortcut("s-refresh", "refresh"),
                shortcut("s-clean", "clean"),
                shortcut("s-dash", "dash"),
            ),
        )
        val offers = PluginEntryPlan.offered(listOf(p), listOf(env(10), env(11)), canHost, noProfile)
        assertEquals(6, offers.size)
        assertEquals(
            setOf(10L, 11L).flatMap { id ->
                listOf(
                    PluginEntryTarget.TerminalAction("a.dev.one", id, "refresh"),
                    PluginEntryTarget.EnvironmentAction("a.dev.one", id, "clean"),
                    PluginEntryTarget.Panel("a.dev.one", id, "dash"),
                )
            }.toSet(),
            offers.map { it.target }.toSet(),
        )
        val refresh = offers.first { it.target is PluginEntryTarget.TerminalAction }
        assertEquals("refresh", refresh.shortcut?.target)
        assertEquals("s-refresh", refresh.shortcut?.id)
    }

    @Test
    fun `offered needs a shortcuts declaration — contributions alone are not offers`() {
        val p = plugin(
            terminalActions = listOf(terminalAction("refresh")),
            panels = listOf(panel("dash")),
        )
        val offers = PluginEntryPlan.offered(listOf(p), listOf(env()), canHost, noProfile)
        assertTrue(offers.isEmpty())
    }

    @Test
    fun `offered skips unknown ids and duplicate targets`() {
        val p = plugin(
            terminalActions = listOf(terminalAction("refresh")),
            pages = listOf(page("pg")),
            shortcuts = listOf(
                shortcut("s-ghost", "ghost"),   // names no contribution
                shortcut("s-a", "refresh"),
                shortcut("s-b", "refresh"),     // same target as s-a
            ),
        )
        val offers = PluginEntryPlan.offered(listOf(p), listOf(env()), canHost, noProfile)
        assertEquals(1, offers.size)
        assertEquals("s-a", offers.single().shortcut?.id) // first declaration wins
    }

    @Test
    fun `offered lists a shortcut aimed at a page with a page launch`() {
        val p = plugin(
            pages = listOf(page("pg")),
            shortcuts = listOf(shortcut("s-page", "pg")),
        )
        val offers = PluginEntryPlan.offered(listOf(p), listOf(env()), canHost, noProfile)
        val offer = offers.single()
        assertEquals("s-page", offer.shortcut?.id)
        assertEquals(PluginEntryTarget.Page(p.id, env().id, "pg"), offer.target)
        assertEquals("pg", (offer.launch as PluginEntryLaunch.Page).page.id)
    }

    @Test
    fun `a page target resolves while its page exists and goes stale when it is removed`() {
        val p = plugin(pages = listOf(page("pg")))
        val target = PluginEntryTarget.Page(p.id, env().id, "pg")
        assertTrue(resolve(target, listOf(p), listOf(env())) is PluginEntryResolution.Ready)
        val gone = plugin(pages = emptyList())
        assertEquals(
            PluginEntryResolution.Invalid(PluginEntryInvalidReason.TargetMissing),
            resolve(target, listOf(gone), listOf(env())),
        )
        assertEquals(target, PluginEntryTarget.parse(target.key))
    }

    @Test
    fun `offered skips disabled plugins and unresolvable pairs`() {
        val off = plugin(
            enabled = false,
            terminalActions = listOf(terminalAction("refresh")),
            shortcuts = listOf(shortcut("s", "refresh")),
        )
        val scoped = plugin(
            id = "b.dev.two",
            environments = setOf(99L),
            terminalActions = listOf(terminalAction("refresh")),
            shortcuts = listOf(shortcut("s", "refresh")),
        )
        val offers = PluginEntryPlan.offered(
            listOf(off, scoped), listOf(env()), canHost, noProfile,
        )
        assertTrue(offers.isEmpty())
    }

    // -- bootDue ---------------------------------------------------------------

    private fun bootPlugin(
        id: String = "a.dev.one",
        capabilities: Set<PluginCapability> = setOf(PluginCapability.Background),
        enabled: Boolean = true,
        environments: Set<Long>? = null,
        onBoot: List<OnBootContribution> = listOf(bootContribution("boot")),
    ) = plugin(
        id = id,
        enabled = enabled,
        environments = environments,
        capabilities = capabilities,
        onBoot = onBoot,
    )

    private fun bootKey(
        pluginId: String,
        envId: Long,
        contributionId: String = "boot",
    ) = PluginEntryTarget.Boot(pluginId, envId, contributionId).key

    @Test
    fun `bootDue runs enabled boot targets in key order`() {
        val p = bootPlugin(
            onBoot = listOf(
                bootContribution("boot-b", script = "scripts/b.sh"),
                bootContribution("boot-a", script = "scripts/a.sh"),
            ),
        )
        val keys = setOf(
            PluginEntryTarget.Boot("a.dev.one", 10L, "boot-b").key,
            PluginEntryTarget.Boot("a.dev.one", 10L, "boot-a").key,
        )
        val due = PluginEntryPlan.bootDue(
            keys, listOf(p), listOf(env()), repairMode = false, canHost, noProfile,
        )
        assertEquals(
            listOf("scripts/a.sh", "scripts/b.sh"),
            due.map { it.launch.script },
        )
    }

    @Test
    fun `bootDue drops keys whose contribution is gone`() {
        val p = bootPlugin() // declares only "boot"
        val keys = setOf(
            bootKey("a.dev.one", 10L, "boot"),
            bootKey("a.dev.one", 10L, "removed"),
        )
        val due = PluginEntryPlan.bootDue(
            keys, listOf(p), listOf(env()), repairMode = false, canHost, noProfile,
        )
        assertEquals(1, due.size)
        assertEquals("boot", due.single().target.contributionId)
    }

    @Test
    fun `bootDue is empty in repair mode`() {
        val due = PluginEntryPlan.bootDue(
            setOf(bootKey("a.dev.one", 10L)),
            listOf(bootPlugin()), listOf(env()), repairMode = true, canHost, noProfile,
        )
        assertTrue(due.isEmpty())
    }

    @Test
    fun `bootDue requires the background capability`() {
        val noCap = bootPlugin(capabilities = emptySet())
        val due = PluginEntryPlan.bootDue(
            setOf(bootKey("a.dev.one", 10L)),
            listOf(noCap), listOf(env()), repairMode = false, canHost, noProfile,
        )
        assertTrue(due.isEmpty())
    }

    @Test
    fun `bootDue skips disabled plugins, missing environments and non-boot keys`() {
        val keys = setOf(
            bootKey("a.dev.one", 10L),                              // disabled plugin
            bootKey("b.dev.two", 10L),                              // environment gone
            PluginEntryTarget.Panel("c.dev.three", 10L, "dash").key, // not a boot target
            "garbage",
        )
        val plugins = listOf(
            bootPlugin(id = "a.dev.one", enabled = false),
            bootPlugin(id = "b.dev.two"),
            bootPlugin(id = "c.dev.three"),
        )
        val due = PluginEntryPlan.bootDue(
            keys, plugins, emptyList(), repairMode = false, canHost, noProfile,
        )
        assertTrue(due.isEmpty())
    }

    // -- homeEntries -----------------------------------------------------------

    @Test
    fun `homeEntries keeps order and marks invalid rows`() {
        val keys = listOf(
            actionTarget.key,
            PluginEntryTarget.Panel("gone.dev", 10L, "x").key,
            "not a key",
        )
        val entries = PluginEntryPlan.homeEntries(
            keys, listOf(pluginWithAction), listOf(env()), repairMode = false, canHost, noProfile,
        )
        assertEquals(2, entries.size)
        assertTrue(entries[0].resolution is PluginEntryResolution.Ready)
        assertEquals(
            PluginEntryInvalidReason.PluginMissing,
            (entries[1].resolution as PluginEntryResolution.Invalid).reason,
        )
    }

    @Test
    fun `homeEntries in repair mode holds every row instead of calling its plugin missing`() {
        val keys = listOf(actionTarget.key, PluginEntryTarget.Panel("gone.dev", 10L, "x").key)
        // The dormant store publishes no plugins; the rows must still say why they wait.
        val entries = PluginEntryPlan.homeEntries(
            keys, emptyList(), listOf(env()), repairMode = true, canHost, noProfile,
        )
        assertEquals(
            listOf(PluginEntryInvalidReason.RepairMode, PluginEntryInvalidReason.RepairMode),
            entries.map { (it.resolution as PluginEntryResolution.Invalid).reason },
        )
        assertEquals(keys, entries.map { it.target.key })
    }

    @Test
    fun `stored resolves as usual outside repair mode`() {
        val resolution = PluginEntryPlan.stored(
            actionTarget, listOf(pluginWithAction), listOf(env()), repairMode = false, canHost, noProfile,
        )
        assertTrue(resolution is PluginEntryResolution.Ready)
    }

    // -- bootOffers ------------------------------------------------------------

    @Test
    fun `bootOffers lists every onBoot contribution per applicable environment`() {
        val p = bootPlugin(
            onBoot = listOf(
                bootContribution("sync", script = "scripts/sync.sh", title = "Sync"),
                bootContribution("cache", script = "scripts/cache.sh"),
            ),
        )
        val offers = PluginEntryPlan.bootOffers(
            listOf(p), listOf(env(10), env(11)), canHost, noProfile,
        )
        assertEquals(
            setOf(
                PluginEntryTarget.Boot("a.dev.one", 10L, "sync"),
                PluginEntryTarget.Boot("a.dev.one", 11L, "sync"),
                PluginEntryTarget.Boot("a.dev.one", 10L, "cache"),
                PluginEntryTarget.Boot("a.dev.one", 11L, "cache"),
            ),
            offers.map { it.target }.toSet(),
        )
        val sync = offers.first {
            it.target.environmentId == 10L && it.target.contributionId == "sync"
        }
        assertEquals("Sync", sync.title.resolve("en"))
        assertEquals(10L, sync.environment.id)
        // No contribution title: the plugin name stands in, like PluginEntryLaunch.Boot.
        val cache = offers.first { it.target.contributionId == "cache" }
        assertEquals("a.dev.one", cache.title.resolve("en"))
    }

    @Test
    fun `bootOffers needs an enabled plugin declaring background`() {
        val noCap = bootPlugin(capabilities = emptySet())
        val off = bootPlugin(enabled = false)
        val offers = PluginEntryPlan.bootOffers(
            listOf(noCap, off), listOf(env()), canHost, noProfile,
        )
        assertTrue(offers.isEmpty())
    }

    @Test
    fun `bootOffers skips environments the plugin cannot script in`() {
        val scoped = bootPlugin(environments = setOf(99L))
        val offers = PluginEntryPlan.bootOffers(
            listOf(scoped), listOf(env(10), env(99)), canHost, noProfile,
        )
        assertEquals(listOf(99L), offers.map { it.target.environmentId })
        val noHost = PluginEntryPlan.bootOffers(
            listOf(bootPlugin()), listOf(env()), { false }, noProfile,
        )
        assertTrue(noHost.isEmpty())
    }

    @Test
    fun `bootOffers dedupes repeated contribution ids`() {
        val p = bootPlugin(
            onBoot = listOf(bootContribution("boot"), bootContribution("boot")),
        )
        val offers = PluginEntryPlan.bootOffers(listOf(p), listOf(env()), canHost, noProfile)
        assertEquals(1, offers.size)
    }
}
