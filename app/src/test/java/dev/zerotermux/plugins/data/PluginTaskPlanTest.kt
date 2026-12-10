package dev.zerotermux.plugins.data

import dev.zerotermux.environment.Distribution
import dev.zerotermux.environment.EnvironmentStatus
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.plugins.BackgroundTaskContribution
import dev.zerotermux.plugins.InstalledPlugin
import dev.zerotermux.plugins.LocalizedText
import dev.zerotermux.plugins.PluginContributions
import dev.zerotermux.plugins.PluginManifest
import dev.zerotermux.plugins.PluginRequires
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PluginTaskPlanTest {

    private fun task(id: String, everyMinutes: Int = 60) = BackgroundTaskContribution(
        id = id,
        title = LocalizedText(mapOf("en" to id)),
        script = "scripts/$id.sh",
        everyMinutes = everyMinutes,
    )

    private fun plugin(
        id: String,
        enabled: Boolean = true,
        environments: Set<Long>? = null,
        tasks: List<BackgroundTaskContribution> = listOf(task("backup")),
        declaredEnvironments: Set<String>? = null,
    ) = InstalledPlugin(
        manifest = PluginManifest(
            id = id,
            version = "1.0.0",
            minAppVersion = 1,
            name = LocalizedText(mapOf("en" to id)),
            summary = LocalizedText(mapOf("en" to "")),
            description = LocalizedText(mapOf("en" to "")),
            developer = "dev",
            license = "MIT",
            sourceUrl = "https://example.com",
            environments = declaredEnvironments,
            capabilities = emptySet(),
            requires = PluginRequires(),
            contributions = PluginContributions(backgroundTasks = tasks),
        ),
        previousVersion = null,
        enabled = enabled,
        environments = environments,
    )

    private fun env(id: Long, distribution: Distribution = Distribution.Debian) = LinuxEnvironment(
        id = id,
        distribution = distribution,
        runtime = RuntimeKind.PRoot,
        storage = "0 MB",
        status = EnvironmentStatus.Stopped,
    )

    @Test
    fun `scheduled lists every task of enabled plugins`() {
        val a = plugin("a.dev.one", tasks = listOf(task("one"), task("two", 15)))
        val b = plugin("b.dev.two")
        val scheduled = PluginTaskPlan.scheduled(listOf(a, b), stopped = emptySet(), repairMode = false)
        assertEquals(3, scheduled.size)
        assertEquals(setOf("a.dev.one/one", "a.dev.one/two", "b.dev.two/backup"),
            scheduled.map { PluginTaskPlan.key(it.first.id, it.second.id) }.toSet())
    }

    @Test
    fun `scheduled skips disabled plugins and stopped tasks`() {
        val off = plugin("off.dev", enabled = false)
        val on = plugin("on.dev", tasks = listOf(task("keep"), task("halt")))
        val scheduled = PluginTaskPlan.scheduled(
            listOf(off, on),
            stopped = setOf(PluginTaskPlan.key("on.dev", "halt")),
            repairMode = false,
        )
        assertEquals(listOf(PluginTaskPlan.key("on.dev", "keep")),
            scheduled.map { PluginTaskPlan.key(it.first.id, it.second.id) })
    }

    @Test
    fun `scheduled is empty in repair mode`() {
        val scheduled = PluginTaskPlan.scheduled(
            listOf(plugin("a.dev")),
            stopped = emptySet(),
            repairMode = true,
        )
        assertTrue(scheduled.isEmpty())
    }

    @Test
    fun `envsFor keeps only environments the plugin applies to that host scripts`() {
        val p = plugin("a.dev")
        val debian = env(10, Distribution.Debian)
        val ubuntu = env(11, Distribution.Ubuntu)
        val termux = env(3, Distribution.Termux)
        val envs = PluginTaskPlan.envsFor(
            p,
            listOf(debian, ubuntu, termux),
            scriptApplies = { it.distribution != Distribution.Termux },
        )
        assertEquals(listOf(debian, ubuntu), envs)
    }

    @Test
    fun `envsFor honours the user's environment scope`() {
        val scoped = plugin("a.dev", environments = setOf(10L))
        val envs = PluginTaskPlan.envsFor(
            scoped,
            listOf(env(10), env(11)),
            scriptApplies = { true },
        )
        assertEquals(listOf(10L), envs.map { it.id })
    }
}
