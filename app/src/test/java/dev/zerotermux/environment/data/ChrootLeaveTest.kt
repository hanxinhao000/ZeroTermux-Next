package dev.zerotermux.environment.data

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** In-memory [FlagStore] for the chroot-leave switch. */
private class LeaveFlags : FlagStore {
    private val values = mutableMapOf<String, Boolean>()
    override fun get(key: String): Boolean = values[key] ?: false
    override fun put(key: String, value: Boolean) {
        values[key] = value
    }
}

/** The debug switch defaults off, persists its choice, and release builds ignore a stored on. */
class ChrootLeaveTest {

    @Test
    fun `switch defaults off and persists`() {
        val store = LeaveFlags()
        val settings = ChrootLeaveSettings(store, allowed = true)
        assertFalse(settings.enabled.value)
        settings.setEnabled(true)
        assertTrue(settings.enabled.value)
        // A new instance on the same store sees the persisted choice.
        assertTrue(ChrootLeaveSettings(store, allowed = true).enabled.value)
    }

    @Test
    fun `release builds ignore a stored on`() {
        val store = LeaveFlags()
        store.put("chroot_leave", true)
        val settings = ChrootLeaveSettings(store, allowed = false)
        assertFalse(settings.enabled.value)
        settings.setEnabled(true)
        assertFalse(settings.enabled.value)
        assertTrue(store.get("chroot_leave"))
    }
}
