package dev.zerotermux.environment.data

import dev.zerotermux.runtime.data.GuestGroup
import org.junit.Assert.assertEquals
import org.junit.Test

class AndroidGroupsTest {

    @Test
    fun groupLinesParseIntoGuestGroups() {
        assertEquals(
            listOf(GuestGroup(1015, "sdcard_rw"), GuestGroup(3003, "inet")),
            parseGroupLines(arrayOf("1015\tsdcard_rw", "3003\tinet")),
        )
    }

    @Test
    fun groupLinesDropMalformedEntries() {
        assertEquals(
            listOf(GuestGroup(3003, "inet")),
            parseGroupLines(
                arrayOf(
                    "3003\tinet",
                    "not-a-gid\tinet",
                    "4001\t",
                    "no-tab-at-all",
                    "\tnoname",
                ),
            ),
        )
    }

    @Test
    fun groupLinesKeepTheFirstEntryPerGid() {
        // ids.c already dedups, but a repeated gid must not produce two /etc/group lines.
        assertEquals(
            listOf(GuestGroup(3003, "inet")),
            parseGroupLines(arrayOf("3003\tinet", "3003\tinet_again")),
        )
    }

    @Test
    fun groupLinesAcceptAnEmptySet() {
        assertEquals(emptyList<GuestGroup>(), parseGroupLines(emptyArray()))
    }
}
