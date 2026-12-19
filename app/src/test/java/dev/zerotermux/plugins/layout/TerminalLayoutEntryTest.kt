package dev.zerotermux.plugins.layout

import dev.zerotermux.plugins.LocalizedText
import org.junit.Assert.assertEquals
import org.junit.Test

class TerminalLayoutEntryTest {
    private val key = TerminalLayoutKey("dev.example.layout", "wide")
    private val layout = TerminalLayout(LayoutLeaf(LayoutElement.Terminal, "term"))
    private val valid = PluginTerminalLayoutEntry(key, LocalizedText(mapOf("en" to "Wide")), TerminalLayoutCheck.Valid(layout))

    private fun state(
        entries: List<PluginTerminalLayoutEntry> = listOf(valid),
        applies: Boolean = true,
        paused: Set<String> = emptySet(),
        failure: String? = null,
        repair: Boolean = false,
        selected: TerminalLayoutKey? = key,
    ) = terminalLayoutState(selected, entries, { applies }, paused, failure, repair)

    @Test
    fun `the default is the default`() {
        assertEquals(TerminalLayoutState.Default, state(selected = null))
    }

    @Test
    fun `a valid offered pick applies`() {
        assertEquals(TerminalLayoutState.Applied(key, layout), state())
    }

    @Test
    fun `each fallback names its reason`() {
        val problems = listOf(TerminalLayoutProblem(TerminalLayoutProblem.Kind.InvalidJson, ""))
        val invalid = valid.copy(check = TerminalLayoutCheck.Invalid(problems))
        assertEquals(TerminalLayoutState.FellBack(key, TerminalLayoutFallback.Invalid(problems)), state(entries = listOf(invalid)))
        assertEquals(TerminalLayoutState.FellBack(key, TerminalLayoutFallback.Unavailable), state(applies = false))
        assertEquals(
            TerminalLayoutState.FellBack(key, TerminalLayoutFallback.Paused(TerminalLayoutPause.Breaker)),
            state(paused = setOf(key.pluginId)),
        )
        assertEquals(TerminalLayoutState.FellBack(key, TerminalLayoutFallback.DrawFailed("boom")), state(failure = "boom"))
        assertEquals(TerminalLayoutState.FellBack(key, TerminalLayoutFallback.RepairMode), state(repair = true))
    }
}
