package dev.zerotermux.plugins.layout

import dev.zerotermux.plugins.layout.TerminalLayoutEvent.DrawFailed
import dev.zerotermux.plugins.layout.TerminalLayoutEvent.Offered
import dev.zerotermux.plugins.layout.TerminalLayoutEvent.PluginGone
import dev.zerotermux.plugins.layout.TerminalLayoutEvent.PushedCleared
import dev.zerotermux.plugins.layout.TerminalLayoutEvent.RepairModeChanged
import dev.zerotermux.plugins.layout.TerminalLayoutEvent.Resumed
import dev.zerotermux.plugins.layout.TerminalLayoutEvent.Selected
import dev.zerotermux.plugins.layout.TerminalLayoutEvent.Suspended
import dev.zerotermux.plugins.layout.TerminalLayoutEvent.Withdrawn
import dev.zerotermux.plugins.layout.TerminalLayoutProblem.Kind
import dev.zerotermux.plugins.layout.TerminalLayoutSource.Package
import dev.zerotermux.plugins.layout.TerminalLayoutSource.Program
import org.junit.Assert.assertEquals
import org.junit.Test

class TerminalLayoutMachineTest {

    private val compact = TerminalLayoutKey("dev.example.layouts", "compact")
    private val wide = TerminalLayoutKey("dev.example.layouts", "wide")
    private val other = TerminalLayoutKey("dev.example.other", "panel")

    private val first = TerminalLayout(LayoutLeaf(LayoutElement.Terminal, "term"))
    private val second = TerminalLayout(
        LayoutContainer(
            LayoutContainerKind.Column,
            "root",
            listOf(LayoutLeaf(LayoutElement.Terminal, "term"), LayoutLeaf(LayoutElement.Keys(true), "keys")),
        ),
    )
    private val problems = listOf(TerminalLayoutProblem(Kind.NoTerminal, "portrait"))

    private fun valid(layout: TerminalLayout, source: TerminalLayoutSource = Program) =
        TerminalLayoutOffer(TerminalLayoutCheck.Valid(layout), source)

    private fun invalid(source: TerminalLayoutSource = Program) = TerminalLayoutOffer(TerminalLayoutCheck.Invalid(problems), source)

    private fun run(vararg events: TerminalLayoutEvent, from: TerminalLayoutMachine = TerminalLayoutMachine()) =
        events.fold(from) { machine, event -> machine.on(event) }

    private fun applied(key: TerminalLayoutKey, layout: TerminalLayout) = TerminalLayoutState.Applied(key, layout)

    private fun fellBack(key: TerminalLayoutKey, reason: TerminalLayoutFallback) = TerminalLayoutState.FellBack(key, reason)

    private val unavailable = TerminalLayoutFallback.Unavailable

    @Test
    fun `the default terminal shows until the person picks a layout, whatever plugins offer`() {
        assertEquals(TerminalLayoutState.Default, TerminalLayoutMachine().state)
        assertEquals(
            "installing or offering never switches the terminal",
            TerminalLayoutState.Default,
            run(Offered(compact, valid(first, Package)), Offered(other, valid(second))).state,
        )
    }

    @Test
    fun `a picked layout takes effect once offered and valid`() {
        val waiting = run(Selected(compact))
        assertEquals(fellBack(compact, unavailable), waiting.state)
        assertEquals(applied(compact, first), waiting.on(Offered(compact, valid(first))).state)
        assertEquals(applied(compact, first), run(Offered(compact, valid(first)), Selected(compact)).state)
        assertEquals(TerminalLayoutState.Default, run(Offered(compact, valid(first)), Selected(compact), Selected(null)).state)
    }

    @Test
    fun `a layout that fails its check shows the default with its problems until a valid one arrives`() {
        val broken = run(Selected(compact), Offered(compact, invalid()))
        assertEquals(fellBack(compact, TerminalLayoutFallback.Invalid(problems)), broken.state)
        assertEquals("a usable version takes effect without picking again", applied(compact, second), broken.on(Offered(compact, valid(second))).state)
    }

    @Test
    fun `an update that fails its check brings back the default, and a valid one the layout`() {
        val inEffect = run(Selected(compact), Offered(compact, valid(first)))
        assertEquals("a valid update replaces the structure", applied(compact, second), inEffect.on(Offered(compact, valid(second))).state)
        val broken = inEffect.on(Offered(compact, invalid()))
        assertEquals(fellBack(compact, TerminalLayoutFallback.Invalid(problems)), broken.state)
        assertEquals(applied(compact, second), broken.on(Offered(compact, valid(second))).state)
    }

    @Test
    fun `a layout the plugin stops offering shows the default until offered again`() {
        val withdrawn = run(Selected(compact), Offered(compact, valid(first)), Offered(wide, valid(second)), Withdrawn(compact))
        assertEquals(fellBack(compact, unavailable), withdrawn.state)
        assertEquals(setOf(wide), withdrawn.offers.keys)
        assertEquals(applied(compact, first), withdrawn.on(Offered(compact, valid(first))).state)
    }

    @Test
    fun `a plugin that goes takes all its layouts and only its own`() {
        val machine = run(
            Offered(compact, valid(first, Package)),
            Offered(wide, valid(second)),
            Offered(other, valid(second)),
            Selected(compact),
            PluginGone(compact.pluginId),
        )
        assertEquals(fellBack(compact, unavailable), machine.state)
        assertEquals(setOf(other), machine.offers.keys)
    }

    @Test
    fun `cleared pushed data takes the program's layouts and leaves the package's`() {
        val machine = run(
            Offered(compact, valid(first, Package)),
            Offered(wide, valid(second)),
            Offered(other, valid(second)),
            Selected(wide),
            PushedCleared(wide.pluginId),
        )
        assertEquals(fellBack(wide, unavailable), machine.state)
        assertEquals(setOf(compact, other), machine.offers.keys)
        assertEquals(applied(compact, first), machine.on(Selected(compact)).state)
    }

    @Test
    fun `nothing here reacts to a program exiting, so its last structure stays`() {
        // There is no event for it: the instance stopping or crashing leaves pushed data in place (spec 3.4, 6.3).
        val inEffect = run(Selected(compact), Offered(compact, valid(first)))
        assertEquals(applied(compact, first), inEffect.state)
    }

    @Test
    fun `a suspended plugin's layouts show the default, and its pushed ones are dropped`() {
        val suspended = run(
            Selected(compact),
            Offered(compact, valid(first)),
            Offered(wide, valid(second, Package)),
            Offered(other, valid(second)),
            Suspended(compact.pluginId, TerminalLayoutPause.Breaker),
        )
        assertEquals(fellBack(compact, TerminalLayoutFallback.Paused(TerminalLayoutPause.Breaker)), suspended.state)
        assertEquals(setOf(wide, other), suspended.offers.keys)
        assertEquals(
            "a package layout of the paused plugin is hidden too",
            fellBack(wide, TerminalLayoutFallback.Paused(TerminalLayoutPause.Breaker)),
            suspended.on(Selected(wide)).state,
        )
        assertEquals("other plugins carry on", applied(other, second), suspended.on(Selected(other)).state)
        assertEquals("pushes while paused are refused", suspended, suspended.on(Offered(compact, valid(first))))
    }

    @Test
    fun `resuming waits for the program to push again, while package layouts come straight back`() {
        val resumed = run(
            Selected(compact),
            Offered(compact, valid(first)),
            Offered(wide, valid(second, Package)),
            Suspended(compact.pluginId, TerminalLayoutPause.Person),
            Resumed(compact.pluginId),
        )
        assertEquals(fellBack(compact, unavailable), resumed.state)
        assertEquals(applied(compact, first), resumed.on(Offered(compact, valid(first))).state)
        assertEquals(applied(wide, second), resumed.on(Selected(wide)).state)
    }

    @Test
    fun `a layout the app fails to draw shows the default until the person picks it again`() {
        val failed = run(Selected(compact), Offered(compact, valid(first, Package)), DrawFailed(compact, "IllegalStateException: no room"))
        val reason = TerminalLayoutFallback.DrawFailed("IllegalStateException: no room")
        assertEquals(fellBack(compact, reason), failed.state)
        assertEquals("a new version does not bring it back unasked", fellBack(compact, reason), failed.on(Offered(compact, valid(second))).state)
        assertEquals(applied(compact, first), failed.on(Selected(compact)).state)
    }

    @Test
    fun `a draw failure of a layout no longer in effect is stale`() {
        val switched = run(Offered(compact, valid(first)), Offered(wide, valid(second)), Selected(compact), Selected(wide))
        assertEquals(switched, switched.on(DrawFailed(compact, "late")))
        val broken = run(Selected(compact), Offered(compact, invalid()))
        assertEquals(broken, broken.on(DrawFailed(compact, "late")))
    }

    @Test
    fun `switching to another layout and back gives the first a fresh try`() {
        val machine = run(Offered(compact, valid(first)), Offered(wide, valid(second)), Selected(compact), DrawFailed(compact, "boom"), Selected(wide))
        assertEquals(applied(wide, second), machine.state)
        assertEquals(applied(compact, first), machine.on(Selected(compact)).state)
    }

    @Test
    fun `repair mode always shows the default and leaves everything else as it was`() {
        val inEffect = run(Selected(compact), Offered(compact, valid(first)))
        val repairing = inEffect.on(RepairModeChanged(true))
        assertEquals(fellBack(compact, TerminalLayoutFallback.RepairMode), repairing.state)
        assertEquals(applied(compact, first), repairing.on(RepairModeChanged(false)).state)
        assertEquals(TerminalLayoutState.Default, repairing.on(Selected(null)).state)
        assertEquals("nothing of the plugin is drawn, so nothing can fail", repairing, repairing.on(DrawFailed(compact, "boom")))
        val failed = run(DrawFailed(compact, "boom"), RepairModeChanged(true), RepairModeChanged(false), from = inEffect)
        assertEquals(fellBack(compact, TerminalLayoutFallback.DrawFailed("boom")), failed.state)
    }

    @Test
    fun `selection keys read as terminal settings store them`() {
        assertEquals("dev.example.layouts/compact", compact.key)
    }
}
