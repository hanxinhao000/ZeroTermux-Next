package dev.zerotermux.terminal

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * TermlibScrollback reaches into termlib by name; this pins those names to the termlib on the
 * classpath, so an upgrade that renames or reshapes them fails here instead of silently leaving
 * every session at termlib's 1000 lines.
 */
class TermlibScrollbackTest {
    private val loader = javaClass.classLoader

    @Test
    fun theEmulatorStillHoldsItsScrollbackHistoryInAField() {
        // Not initialised: the emulator's class loads the native library, absent in unit tests.
        val emulator = Class.forName("org.connectbot.terminal.TerminalEmulatorImpl", false, loader)
        val field = emulator.getDeclaredField("scrollback")
        assertEquals("org.connectbot.terminal.ScrollbackHistory", field.type.name)
    }

    @Test
    fun aHistoryBuiltWithALimitKeepsThatLimit() {
        val history = Class.forName("org.connectbot.terminal.ScrollbackHistory", true, loader)
        val built = history.getDeclaredConstructor(Int::class.javaPrimitiveType).apply { isAccessible = true }.newInstance(5000)
        val limit = history.getDeclaredField("limit").apply { isAccessible = true }
        assertEquals(5000, limit.getInt(built))
    }
}
