package dev.zerotermux.environment

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RuntimeProfileTest {

    // region isValidBindGuest

    @Test
    fun bindGuestRejectsTheContainerRoot() {
        // "/" used to pass the dialog's check and then crash ruri's launch require;
        // mounting over the root would hide the whole rootfs anyway.
        assertFalse(isValidBindGuest("/"))
        assertFalse(isValidBindGuest("relative/path"))
        assertFalse(isValidBindGuest(""))
        assertTrue(isValidBindGuest("/etc"))
        assertTrue(isValidBindGuest("/root/projects"))
    }

    // endregion

    // region parseDnsServers

    @Test
    fun parseDnsServersReadsCommaSpaceAndNewlineSeparatedAddresses() {
        assertEquals(
            listOf("1.1.1.1", "8.8.8.8", "2001:4860:4860::8888"),
            parseDnsServers("1.1.1.1, 8.8.8.8\n2001:4860:4860::8888"),
        )
        assertEquals(emptyList<String>(), parseDnsServers(""))
        assertEquals(emptyList<String>(), parseDnsServers("  , \n "))
    }

    @Test
    fun parseDnsServersTreatsTabsAndCarriageReturnsAsSeparators() {
        // Pasted lists bring \t and \r; they used to survive inside a token and
        // crash the launch-time single-token check.
        assertEquals(
            listOf("1.1.1.1", "8.8.8.8"),
            parseDnsServers("1.1.1.1\t8.8.8.8\r\n"),
        )
    }

    @Test
    fun parseDnsServersRejectsNonAddressEntries() {
        // resolv.conf's nameserver takes IP literals only; one bad entry invalidates
        // the whole field instead of being dropped or reaching the launch require.
        assertNull(parseDnsServers("1.1.1.1, dns.google"))
        assertNull(parseDnsServers("nameserver 1.1.1.1"))
        assertNull(parseDnsServers("999.999.999.999"))
        assertNull(parseDnsServers("1.1.1.1;rm -rf /"))
        // Whitespace inside a token cannot occur after splitting, but a token the
        // splitter cannot produce must still never validate.
        assertNull(parseDnsServers("1.1.1.1\u00A08.8.8.8"))
    }

    // endregion
}
