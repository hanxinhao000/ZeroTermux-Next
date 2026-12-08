package dev.zerotermux.plugins

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The shared "works in" line: only the restrictions a plugin declares are named — a
 * runtime-only plugin reads "PRoot", never "all environments · PRoot" — and "all
 * environments" appears only when neither side restricts the plugin.
 */
class PluginScopeTest {

    @Test
    fun unrestrictedPluginHasNoFacts() {
        assertNull(pluginScopeFacts(null, null, ", "))
    }

    @Test
    fun runtimeOnlyRestrictionNamesJustTheRuntime() {
        assertEquals(listOf("PRoot"), pluginScopeFacts(null, listOf("PRoot"), ", "))
        assertEquals(
            listOf("PRoot, chroot"),
            pluginScopeFacts(null, listOf("PRoot", "chroot"), ", "),
        )
    }

    @Test
    fun environmentOnlyRestrictionNamesJustTheEnvironments() {
        assertEquals(
            listOf("Debian, Ubuntu"),
            pluginScopeFacts(listOf("Debian", "Ubuntu"), null, ", "),
        )
    }

    @Test
    fun bothRestrictionsJoinAsSeparateFacts() {
        assertEquals(
            listOf("Debian, Ubuntu", "PRoot"),
            pluginScopeFacts(listOf("Debian", "Ubuntu"), listOf("PRoot"), ", "),
        )
    }

    @Test
    fun declaredButEmptySideContributesNoFact() {
        // An empty declaration still counts as declared: it is not the "no restriction"
        // null, so the caller never falls back to "all environments" for it.
        assertEquals(emptyList<String>(), pluginScopeFacts(emptyList(), null, ", "))
        assertEquals(listOf("PRoot"), pluginScopeFacts(emptyList(), listOf("PRoot"), ", "))
    }
}
