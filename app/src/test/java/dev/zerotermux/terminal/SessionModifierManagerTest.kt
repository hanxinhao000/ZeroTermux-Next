package dev.zerotermux.terminal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionModifierManagerTest {
    private val ctrl = SessionModifierManager.CTRL
    private val alt = SessionModifierManager.ALT
    private val shift = SessionModifierManager.SHIFT
    private val fn = SessionModifierManager.FN

    @Test
    fun `a tap arms the modifier and the mask carries its bit`() {
        val modifiers = SessionModifierManager()
        modifiers.toggle(ctrl)
        assertTrue(modifiers.ctrl)
        assertTrue(modifiers.isCtrlActive())
        assertEquals(SessionModifierManager.MODIFIER_CTRL, modifiers.mask)
    }

    @Test
    fun `a second tap disarms an armed modifier`() {
        val modifiers = SessionModifierManager()
        modifiers.toggle(alt)
        modifiers.toggle(alt)
        assertFalse(modifiers.alt)
        assertEquals(0, modifiers.mask)
    }

    @Test
    fun `the next key consumes an armed modifier`() {
        val modifiers = SessionModifierManager()
        modifiers.toggle(ctrl)
        modifiers.clearTransients()
        assertFalse(modifiers.ctrl)
        assertEquals(0, modifiers.mask)
    }

    @Test
    fun `a locked modifier survives the next key`() {
        val modifiers = SessionModifierManager()
        modifiers.lock(ctrl)
        modifiers.clearTransients()
        assertTrue(modifiers.ctrl)
        assertEquals(SessionModifierManager.MODIFIER_CTRL, modifiers.mask)
    }

    @Test
    fun `a tap unlocks a locked modifier, and so does a second long press`() {
        val modifiers = SessionModifierManager()
        modifiers.lock(ctrl)
        modifiers.toggle(ctrl)
        assertFalse(modifiers.ctrl)

        modifiers.lock(ctrl)
        modifiers.lock(ctrl)
        assertFalse(modifiers.ctrl)
    }

    @Test
    fun `a long press on an armed modifier locks it instead of arming it twice`() {
        val modifiers = SessionModifierManager()
        modifiers.toggle(ctrl)
        modifiers.lock(ctrl)
        modifiers.clearTransients()
        assertTrue(modifiers.ctrl)
    }

    @Test
    fun `shift adds its own bit to the mask but termlib does not see it`() {
        val modifiers = SessionModifierManager()
        modifiers.toggle(shift)
        assertTrue(modifiers.shift)
        assertEquals(SessionModifierManager.MODIFIER_SHIFT, modifiers.mask)
        assertFalse(modifiers.isShiftActive())
    }

    @Test
    fun `fn is kept but adds no libvterm bit`() {
        val modifiers = SessionModifierManager()
        modifiers.toggle(fn)
        assertTrue(modifiers.fn)
        assertEquals(0, modifiers.mask)
    }

    @Test
    fun `modifiers combine in one mask and clear independently`() {
        val modifiers = SessionModifierManager()
        modifiers.toggle(ctrl)
        modifiers.toggle(alt)
        assertEquals(SessionModifierManager.MODIFIER_CTRL or SessionModifierManager.MODIFIER_ALT, modifiers.mask)
        modifiers.lock(alt)
        modifiers.clearTransients()
        assertEquals(SessionModifierManager.MODIFIER_ALT, modifiers.mask)
    }
}
