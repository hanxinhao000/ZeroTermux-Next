package dev.zerotermux.plugins.region

import dev.zerotermux.plugins.region.RegionBehavior.Cancel
import dev.zerotermux.plugins.region.RegionBehavior.ModifyArgs
import dev.zerotermux.plugins.region.RegionBehavior.ModifyResult
import dev.zerotermux.plugins.region.RegionBehavior.Observe
import dev.zerotermux.plugins.region.RegionBehavior.Replace
import org.junit.Assert.assertEquals
import org.junit.Test

class RegionChainTest {

    private val open = RegionId("session.open", 1)

    private fun link(
        plugin: String,
        order: RegionOrder = RegionOrder.Normal,
        installedAt: Long = 0L,
        behaviors: Set<RegionBehavior> = setOf(Observe),
        schema2: Boolean = false,
    ) = RegionRegistration(
        pluginId = plugin,
        declaration = RegionDeclaration(
            region = open,
            may = behaviors,
            order = order,
            source = if (schema2) RegionSource.Schema2(listOf("hooks.session.opened")) else RegionSource.Schema3,
        ),
        behaviors = behaviors,
        installedAt = installedAt,
    )

    private fun ids(links: List<RegionRegistration>) = links.map { it.pluginId }

    @Test
    fun `tiers come first, outermost early`() {
        val links = listOf(
            link("late", RegionOrder.Late),
            link("normal", RegionOrder.Normal),
            link("early", RegionOrder.Early),
        )
        assertEquals(listOf("early", "normal", "late"), ids(chainOrder(links, emptyList())))
    }

    @Test
    fun `inside a tier install time orders plugins the person has not ordered`() {
        val links = listOf(
            link("c", installedAt = 30),
            link("a", installedAt = 20),
            link("b", installedAt = 10),
        )
        assertEquals(listOf("b", "a", "c"), ids(chainOrder(links, emptyList())))
    }

    @Test
    fun `plugin id breaks a tie in install time`() {
        val links = listOf(link("y", installedAt = 5), link("x", installedAt = 5))
        assertEquals(listOf("x", "y"), ids(chainOrder(links, emptyList())))
    }

    @Test
    fun `the person's order beats install time but not the tier`() {
        val links = listOf(
            link("old", installedAt = 1),
            link("new", installedAt = 9),
            link("newest", installedAt = 10),
            link("first", RegionOrder.Early, installedAt = 50),
        )
        // "new" is ordered ahead; the unlisted ones follow by install time; the early tier stays outside.
        assertEquals(
            listOf("first", "new", "old", "newest"),
            ids(chainOrder(links, listOf("new", "first"))),
        )
    }

    @Test
    fun `schema 2 links sit innermost in plugin id order whatever their tier or install time`() {
        val links = listOf(
            link("b.old", RegionOrder.Early, installedAt = 1, schema2 = true),
            link("a.old", RegionOrder.Late, installedAt = 99, schema2 = true),
            link("z.new", RegionOrder.Late, installedAt = 50),
        )
        assertEquals(
            listOf("z.new", "a.old", "b.old"),
            ids(chainOrder(links, listOf("b.old", "a.old"))),
        )
    }

    @Test
    fun `a translated runtime replacer follows the old hooks`() {
        val links = listOf(
            link("a.runtime", behaviors = setOf(Replace), schema2 = true),
            link("b.hook", schema2 = true),
        )
        assertEquals(listOf("b.hook", "a.runtime"), ids(chainOrder(links, emptyList())))
    }

    @Test
    fun `a lone replacer takes effect`() {
        val chain = resolveChain(open, listOf(link("r", behaviors = setOf(Replace)), link("o")), RegionChoices())
        assertEquals(setOf("r", "o"), ids(chain.links).toSet())
        assertEquals(emptyList<SupersededReplacer>(), chain.superseded)
        assertEquals(emptyList<String>(), chain.undecided)
    }

    @Test
    fun `competing replacers without a choice all stay out and other links stay in`() {
        val chain = resolveChain(
            open,
            listOf(
                link("r1", installedAt = 1, behaviors = setOf(Observe, Replace)),
                link("r2", installedAt = 2, behaviors = setOf(Replace)),
                link("watcher", installedAt = 3, behaviors = setOf(Observe, ModifyArgs)),
            ),
            RegionChoices(),
        )
        assertEquals(listOf("watcher"), ids(chain.links))
        assertEquals(listOf("r1", "r2"), chain.undecided)
        assertEquals(emptyList<SupersededReplacer>(), chain.superseded)
    }

    @Test
    fun `the chosen replacer takes effect and the others are superseded by it`() {
        val choices = RegionChoices().preferring(open, "r2", listOf("r1", "r3"))
        val chain = resolveChain(
            open,
            listOf(
                link("r1", installedAt = 1, behaviors = setOf(Replace)),
                link("r2", installedAt = 2, behaviors = setOf(Replace)),
                link("r3", installedAt = 3, behaviors = setOf(Replace, Cancel)),
                link("wrapper", RegionOrder.Early, behaviors = setOf(ModifyResult)),
            ),
            choices,
        )
        assertEquals(listOf("wrapper", "r2"), ids(chain.links))
        assertEquals(
            listOf(SupersededReplacer("r1", by = "r2"), SupersededReplacer("r3", by = "r2")),
            chain.superseded,
        )
        assertEquals(emptyList<String>(), chain.undecided)
    }

    @Test
    fun `a replacer nobody compared with the chosen one leaves the call undecided`() {
        val choices = RegionChoices().preferring(open, "r1", listOf("r2"))
        val candidates = listOf("r1", "r2", "r3")
        assertEquals(ReplacerResolution.Undecided(candidates), resolveReplacers(candidates, choices.preferences.getValue(open)))
        // Where the newcomer does not apply, the earlier decision still settles the call.
        assertEquals(
            ReplacerResolution.Settled("r1", listOf("r2")),
            resolveReplacers(listOf("r1", "r2"), choices.preferences.getValue(open)),
        )
    }

    @Test
    fun `a later pick overturns the opposite earlier one`() {
        val first = RegionChoices().preferring(open, "a", listOf("b"))
        val second = first.preferring(open, "b", listOf("a"))
        assertEquals(setOf(RegionPreference("b", "a")), second.preferences.getValue(open))
        assertEquals(ReplacerResolution.Settled("b", listOf("a")), resolveReplacers(listOf("a", "b"), second.preferences.getValue(open)))
    }

    @Test
    fun `picking among rivals leaves decisions between the rivals alone`() {
        val choices = RegionChoices()
            .preferring(open, "b", listOf("c"))
            .preferring(open, "a", listOf("b", "c", "a"))
        assertEquals(
            setOf(RegionPreference("b", "c"), RegionPreference("a", "b"), RegionPreference("a", "c")),
            choices.preferences.getValue(open),
        )
    }

    @Test
    fun `a cycle of decisions picks no winner`() {
        val preferences = setOf(
            RegionPreference("a", "b"),
            RegionPreference("b", "c"),
            RegionPreference("c", "a"),
        )
        assertEquals(ReplacerResolution.Undecided(listOf("a", "b", "c")), resolveReplacers(listOf("a", "b", "c"), preferences))
        assertEquals(ReplacerResolution.None, resolveReplacers(emptyList(), preferences))
    }

    @Test
    fun `the person's order is kept per region without repeats and an empty one clears it`() {
        val close = RegionId("session.close", 1)
        val choices = RegionChoices()
            .withOrder(open, listOf("b", "a", "b"))
            .withOrder(close, listOf("c"))
        assertEquals(listOf("b", "a"), choices.order.getValue(open))
        assertEquals(mapOf(open to listOf("b", "a")), choices.withOrder(close, emptyList()).order)
    }
}
