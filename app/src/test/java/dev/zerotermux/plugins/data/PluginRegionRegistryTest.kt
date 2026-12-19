package dev.zerotermux.plugins.data

import dev.zerotermux.plugins.region.RegionBehavior
import dev.zerotermux.plugins.region.RegionBehavior.Cancel
import dev.zerotermux.plugins.region.RegionBehavior.ModifyArgs
import dev.zerotermux.plugins.region.RegionBehavior.Observe
import dev.zerotermux.plugins.region.RegionBehavior.Replace
import dev.zerotermux.plugins.region.RegionChoices
import dev.zerotermux.plugins.region.RegionDeclaration
import dev.zerotermux.plugins.region.RegionDeclarationIssue
import dev.zerotermux.plugins.region.RegionDeclarationProblem
import dev.zerotermux.plugins.region.RegionDeclareResult
import dev.zerotermux.plugins.region.RegionId
import dev.zerotermux.plugins.region.RegionOrder
import dev.zerotermux.plugins.region.RegionPreference
import dev.zerotermux.plugins.region.RegionRegisterResult
import dev.zerotermux.plugins.region.RegionSource
import dev.zerotermux.plugins.region.SupersededReplacer
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PluginRegionRegistryTest {

    private val open = RegionId("session.open", 1)
    private val start = RegionId("environment.start", 1)
    private val stop = RegionId("environment.stop", 1)
    private val input = RegionId("session.input", 1)
    private val output = RegionId("session.output", 1)

    private fun declaration(
        region: RegionId,
        vararg may: RegionBehavior,
        order: RegionOrder = RegionOrder.Normal,
        source: RegionSource = RegionSource.Schema3,
        experimental: Boolean = false,
    ) = RegionDeclaration(region, may.toSet(), order, source, experimental)

    private fun PluginRegionRegistry.declareAndRegister(
        plugin: String,
        installedAt: Long,
        vararg declarations: RegionDeclaration,
    ) {
        assertEquals(RegionDeclareResult.Accepted, declare(plugin, installedAt, declarations.toList()))
        declarations.forEach { assertRegistered(register(plugin, it.region, it.may)) }
    }

    private fun assertRegistered(result: RegionRegisterResult) {
        assertTrue("expected a registration, got $result", result is RegionRegisterResult.Registered)
    }

    private fun rejection(registry: PluginRegionRegistry, vararg declarations: RegionDeclaration) =
        (registry.declare("p", 0L, declarations.toList()) as RegionDeclareResult.Rejected).issues.map { it.problem }

    @Test
    fun `surface order follows the person's order then install time and puts the rest last by id`() {
        val registry = PluginRegionRegistry()
        val menu = RegionId("terminal.menu", 1)
        val bound = declaration(menu, RegionBehavior.ModifyResult)
        registry.declare("b", 20L, listOf(bound))
        registry.declare("a", 30L, listOf(bound))
        registry.declare("c", 10L, listOf(bound))
        assertEquals(listOf("c", "b", "a", "x", "z"), registry.surfaceOrder(menu, listOf("z", "a", "b", "c", "x")))
        registry.setOrder(menu, listOf("a"))
        assertEquals(listOf("a", "c", "b"), registry.surfaceOrder(menu, listOf("a", "b", "c")))
    }

    @Test
    fun `declarations outside the catalog are refused`() {
        val registry = PluginRegionRegistry()
        assertEquals(
            listOf(RegionDeclarationProblem.UnknownRegion),
            rejection(registry, declaration(RegionId("environment.export", 1), Observe)),
        )
        assertEquals(
            listOf(RegionDeclarationProblem.UnsupportedVersion),
            rejection(registry, declaration(RegionId("environment.start", 2), Observe)),
        )
    }

    @Test
    fun `declarations must name behaviors the region offers`() {
        val registry = PluginRegionRegistry()
        assertEquals(listOf(RegionDeclarationProblem.NoBehaviors), rejection(registry, declaration(open)))
        assertEquals(
            listOf(RegionDeclarationProblem.BehaviorNotOffered),
            rejection(registry, declaration(stop, Observe, Cancel)),
        )
    }

    @Test
    fun `experimental regions and behaviors need a schema 3 acceptance`() {
        val registry = PluginRegionRegistry()
        assertEquals(
            listOf(RegionDeclarationProblem.ExperimentalNotAccepted),
            rejection(registry, declaration(input, Observe)),
        )
        assertEquals(
            listOf(RegionDeclarationProblem.ExperimentalNotAccepted),
            rejection(registry, declaration(output, Observe, ModifyArgs)),
        )
        assertEquals(
            listOf(RegionDeclarationProblem.ExperimentalNotAccepted),
            rejection(
                registry,
                declaration(input, Observe, source = RegionSource.Schema2(emptyList()), experimental = true),
            ),
        )
        assertEquals(RegionDeclareResult.Accepted, registry.declare("p", 0L, listOf(declaration(output, Observe))))
        assertEquals(
            RegionDeclareResult.Accepted,
            registry.declare("q", 0L, listOf(declaration(input, Observe, ModifyArgs, experimental = true))),
        )
    }

    @Test
    fun `one bad declaration rejects them all and keeps what was there`() {
        val registry = PluginRegionRegistry()
        registry.declareAndRegister("p", 1L, declaration(open, Observe))
        val duplicate = declaration(start, Observe)
        val result = registry.declare("p", 1L, listOf(duplicate, declaration(stop, Cancel), duplicate))
        assertEquals(
            RegionDeclareResult.Rejected(
                listOf(
                    RegionDeclarationIssue(declaration(stop, Cancel), RegionDeclarationProblem.BehaviorNotOffered),
                    RegionDeclarationIssue(duplicate, RegionDeclarationProblem.DuplicateRegion),
                ),
            ),
            result,
        )
        assertEquals(listOf(declaration(open, Observe)), registry.declarations("p"))
        assertEquals(listOf("p"), registry.registrations(open).map { it.pluginId })
    }

    @Test
    fun `registering beyond the declared bound is refused`() {
        val registry = PluginRegionRegistry()
        registry.declare("p", 0L, listOf(declaration(open, Observe, ModifyArgs)))
        assertEquals(
            RegionRegisterResult.BeyondDeclaration(setOf(Cancel, Replace)),
            registry.register("p", open, setOf(Observe, Cancel, Replace)),
        )
        assertEquals(RegionRegisterResult.NotDeclared, registry.register("p", start, setOf(Observe)))
        assertEquals(RegionRegisterResult.NotDeclared, registry.register("unknown", open, setOf(Observe)))
        assertEquals(RegionRegisterResult.NoBehaviors, registry.register("p", open, emptySet()))
        assertEquals(emptyList<Any>(), registry.registrations(open))

        val registered = registry.register("p", open, setOf(ModifyArgs)) as RegionRegisterResult.Registered
        assertEquals(setOf(ModifyArgs), registered.registration.behaviors)
        assertEquals(setOf(Observe, ModifyArgs), registered.registration.declaration.may)
    }

    @Test
    fun `registering again replaces the plugin's link and unregistering keeps the bound`() {
        val registry = PluginRegionRegistry()
        registry.declare("p", 0L, listOf(declaration(open, Observe, ModifyArgs)))
        assertRegistered(registry.register("p", open, setOf(Observe)))
        assertRegistered(registry.register("p", open, setOf(ModifyArgs)))
        assertEquals(listOf(setOf(ModifyArgs)), registry.registrations(open).map { it.behaviors })

        assertTrue(registry.unregister("p", open))
        assertEquals(false, registry.unregister("p", open))
        assertEquals(emptyList<Any>(), registry.registrations(open))
        assertRegistered(registry.register("p", open, setOf(Observe)))
    }

    @Test
    fun `a narrower update drops the links that no longer fit`() {
        val registry = PluginRegionRegistry()
        registry.declareAndRegister("p", 7L, declaration(open, Observe, Cancel), declaration(start, Observe))
        registry.declare("p", 7L, listOf(declaration(open, Observe), declaration(stop, Observe)))
        assertEquals(emptyList<Any>(), registry.registrations(open))
        assertEquals(emptyList<Any>(), registry.registrations(start))

        registry.declareAndRegister("q", 8L, declaration(open, Observe, ModifyArgs))
        assertRegistered(registry.register("q", open, setOf(Observe)))
        registry.declare("q", 8L, listOf(declaration(open, Observe, order = RegionOrder.Early)))
        val kept = registry.registrations(open).single()
        assertEquals("q", kept.pluginId)
        assertEquals(RegionOrder.Early, kept.declaration.order)
    }

    @Test
    fun `withdrawing or declaring nothing takes a plugin out of every region`() {
        val registry = PluginRegionRegistry()
        registry.declareAndRegister("p", 0L, declaration(open, Observe), declaration(start, Observe))
        registry.declareAndRegister("q", 0L, declaration(open, Observe))
        registry.withdraw("p")
        assertEquals(listOf("q"), registry.registrations(open).map { it.pluginId })
        assertEquals(emptyList<Any>(), registry.registrations(start))
        assertEquals(RegionDeclareResult.Accepted, registry.declare("q", 0L, emptyList()))
        assertEquals(emptyList<Any>(), registry.registrations(open))
        assertEquals(emptyList<RegionDeclaration>(), registry.declarations("q"))
    }

    @Test
    fun `chains follow tier, the person's order and install time, with schema 2 innermost`() {
        val registry = PluginRegionRegistry()
        val schema2 = RegionSource.Schema2(listOf("hooks.session.opened"))
        registry.declareAndRegister("old.b", 1L, declaration(open, Observe, source = schema2))
        registry.declareAndRegister("old.a", 2L, declaration(open, Observe, source = schema2))
        registry.declareAndRegister("late", 3L, declaration(open, Observe, order = RegionOrder.Late))
        registry.declareAndRegister("second", 5L, declaration(open, Observe))
        registry.declareAndRegister("first", 4L, declaration(open, Observe))
        registry.declareAndRegister("early", 6L, declaration(open, Observe, order = RegionOrder.Early))
        assertEquals(
            listOf("early", "first", "second", "late", "old.a", "old.b"),
            registry.chain(open).links.map { it.pluginId },
        )
        registry.setOrder(open, listOf("second"))
        assertEquals(
            listOf("early", "second", "first", "late", "old.a", "old.b"),
            registry.chain(open).links.map { it.pluginId },
        )
    }

    @Test
    fun `replacers are exclusive per call and settle by the person's choice`() {
        val registry = PluginRegionRegistry()
        registry.declareAndRegister("a", 1L, declaration(open, Observe, Replace))
        registry.declareAndRegister("b", 2L, declaration(open, Replace))
        registry.declareAndRegister("watch", 3L, declaration(open, Observe))

        val undecided = registry.chain(open)
        assertEquals(listOf("watch"), undecided.links.map { it.pluginId })
        assertEquals(listOf("a", "b"), undecided.undecided)

        // Where only one of them applies there is nothing to choose.
        val onlyB = registry.chain(open) { it.pluginId != "a" }
        assertEquals(listOf("b", "watch"), onlyB.links.map { it.pluginId })
        assertEquals(emptyList<String>(), onlyB.undecided)

        registry.chooseReplacer(open, "b", listOf("a"))
        val settled = registry.chain(open)
        assertEquals(listOf("b", "watch"), settled.links.map { it.pluginId })
        assertEquals(listOf(SupersededReplacer("a", by = "b")), settled.superseded)

        // A registration that no longer replaces is no longer a rival.
        assertRegistered(registry.register("a", open, setOf(Observe)))
        assertEquals(listOf("a", "b", "watch"), registry.chain(open).links.map { it.pluginId })
        assertEquals(emptyList<SupersededReplacer>(), registry.chain(open).superseded)
    }

    @Test
    fun `choices are loaded from and saved to the store`() {
        val stored = RegionChoices(order = mapOf(open to listOf("b")))
        val saves = mutableListOf<RegionChoices>()
        val store = object : PluginRegionChoiceStore {
            override fun load() = stored
            override fun save(choices: RegionChoices) {
                saves += choices
            }
        }
        val registry = PluginRegionRegistry(choiceStore = store)
        registry.declareAndRegister("a", 1L, declaration(open, Observe))
        registry.declareAndRegister("b", 2L, declaration(open, Observe))
        assertEquals(listOf("b", "a"), registry.chain(open).links.map { it.pluginId })

        registry.setOrder(open, listOf("b"))
        assertEquals(emptyList<RegionChoices>(), saves)
        registry.chooseReplacer(open, "a", listOf("b"))
        assertEquals(
            listOf(stored.copy(preferences = mapOf(open to setOf(RegionPreference("a", "b"))))),
            saves,
        )
        assertEquals(saves.last(), registry.choices())
    }

    @Test
    fun `the memory store keeps the last saved choices`() {
        val store = MemoryRegionChoiceStore()
        val registry = PluginRegionRegistry(choiceStore = store)
        registry.setOrder(open, listOf("x", "y"))
        assertEquals(listOf("x", "y"), store.load().order.getValue(open))
        assertEquals(store.load(), PluginRegionRegistry(choiceStore = store).choices())
    }

    @Test
    fun `concurrent declaring, registering and reading stay consistent`() {
        val registry = PluginRegionRegistry()
        val writers = 16
        val rounds = 200
        val ready = CountDownLatch(1)
        val failures = Collections.synchronizedList(mutableListOf<Throwable>())
        fun worker(body: () -> Unit) = thread {
            try {
                ready.await()
                body()
            } catch (e: Throwable) {
                failures += e
            }
        }
        val threads = (0 until writers).map { index ->
            worker {
                val plugin = "plugin.$index"
                repeat(rounds) { round ->
                    registry.declare(
                        plugin,
                        index.toLong(),
                        listOf(declaration(open, Observe, ModifyArgs), declaration(start, Observe)),
                    )
                    assertRegistered(registry.register(plugin, open, setOf(Observe)))
                    assertRegistered(registry.register(plugin, start, setOf(Observe)))
                    if (round % 3 == 0) registry.unregister(plugin, start)
                    if (round % 7 == 0) registry.chooseReplacer(open, plugin, listOf("plugin.0"))
                }
                assertRegistered(registry.register(plugin, start, setOf(Observe)))
            }
        } + (0 until 2).map {
            worker {
                repeat(rounds * 4) {
                    val links = registry.chain(open).links
                    assertEquals(links.size, links.map { it.pluginId }.toSet().size)
                    registry.registrations(start)
                }
            }
        }
        ready.countDown()
        threads.forEach { it.join(TimeUnit.SECONDS.toMillis(60)) }
        assertEquals(emptyList<Thread>(), threads.filter { it.isAlive })
        assertEquals(emptyList<Throwable>(), failures.toList())

        val expected = (0 until writers).map { "plugin.$it" }
        assertEquals(expected, registry.chain(open).links.map { it.pluginId })
        assertEquals(expected, registry.registrations(start).map { it.pluginId })
    }

    @Test
    fun `links of different environments coexist and one environment can be dropped`() {
        val registry = PluginRegionRegistry()
        registry.declare("p", 1L, listOf(declaration(open, Observe)))
        registry.register("p", open, setOf(Observe), environmentId = 1L)
        registry.register("p", open, setOf(Observe), environmentId = 2L, sessions = setOf(9L))
        val links = registry.registrations(open)
        assertEquals(setOf(1L, 2L), links.mapNotNull { it.environmentId }.toSet())
        assertTrue(links.single { it.environmentId == 1L }.reaches(1L, session = 5L))
        assertTrue(!links.single { it.environmentId == 1L }.reaches(2L))
        assertTrue(links.single { it.environmentId == 2L }.reaches(2L, session = 9L))
        assertTrue(!links.single { it.environmentId == 2L }.reaches(2L, session = 5L))

        registry.unregisterEnvironment("p", 1L)
        assertEquals(listOf<Long?>(2L), registry.registrations(open).map { it.environmentId })
        assertTrue(registry.unregister("p", open, environmentId = 2L))
        assertTrue(registry.registrations(open).isEmpty())
    }

    @Test
    fun `an unscoped link still reaches every environment and replaces by region`() {
        val registry = PluginRegionRegistry()
        registry.declare("p", 1L, listOf(declaration(open, Observe)))
        registry.register("p", open, setOf(Observe))
        registry.register("p", open, setOf(Observe))
        val link = registry.registrations(open).single()
        assertEquals(null, link.environmentId)
        assertTrue(link.reaches(42L, session = 7L))
        assertTrue(registry.unregister("p", open))
    }
}
