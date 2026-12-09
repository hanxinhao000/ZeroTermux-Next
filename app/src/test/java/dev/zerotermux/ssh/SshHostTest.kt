package dev.zerotermux.ssh

import dev.zerotermux.environment.Distribution
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The endpoint triple that identifies a host for the duplicate check in the host dialog. */
class SshHostTest {

    private fun host(id: String, address: String = "nas.local", username: String = "admin", port: Int = 22) =
        SshHost(id, id, address, username, port)

    @Test
    fun `same address username and port conflicts, address ignoring case`() {
        val hosts = listOf(host("a"))
        assertTrue(hosts.hasSameEndpoint(null, "NAS.LOCAL", "admin", 22))
        assertTrue(hosts.hasSameEndpoint(null, "nas.local", "admin", 22))
    }

    @Test
    fun `a different port username or address does not conflict`() {
        val hosts = listOf(host("a"))
        assertFalse(hosts.hasSameEndpoint(null, "nas.local", "admin", 2222))
        assertFalse(hosts.hasSameEndpoint(null, "nas.local", "root", 22))
        assertFalse(hosts.hasSameEndpoint(null, "other.local", "admin", 22))
    }

    @Test
    fun `the host being edited does not conflict with itself`() {
        val hosts = listOf(host("a"))
        assertFalse(hosts.hasSameEndpoint("a", "nas.local", "admin", 22))
        // Editing it onto another host's endpoint still conflicts.
        assertTrue(listOf(host("a"), host("b", address = "pi.local")).hasSameEndpoint("a", "pi.local", "admin", 22))
    }

    @Test
    fun `a remote system is bucketed by the shared id table`() {
        assertEquals(Distribution.Debian, RemoteSystem("raspbian", "Raspberry Pi OS").distribution)
        assertEquals(Distribution.Arch, RemoteSystem("arch", "Arch Linux").distribution)
        assertEquals(Distribution.OpenSuse, RemoteSystem("opensuse-leap", "openSUSE Leap").distribution)
        assertEquals(Distribution.OpenEuler, RemoteSystem("openEuler", "openEuler").distribution)
    }

    @Test
    fun `an unknown remote system stays unmarked and never Termux`() {
        assertNull(RemoteSystem("linuxmint", "Linux Mint").distribution)
        assertNull(RemoteSystem("termux", "Termux").distribution)
    }
}
