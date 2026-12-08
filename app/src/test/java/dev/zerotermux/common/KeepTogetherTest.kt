package dev.zerotermux.common

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class KeepTogetherTest {

    @Test
    fun aShortFactIsBoundWhole() {
        assertEquals("Up 42 min", keepTogether("Up 42 min"))
    }

    @Test
    fun aListOfBoundNamesStillWrapsBetweenNames() {
        // "Debian 13" must never split, but the list may wrap after each comma.
        val names = listOf("Native Termux", "Ubuntu 26.04", "Debian 13").map(::keepTogether)
        val fact = keepTogether(names.joinToString(", "))
        assertTrue(fact.contains("Debian 13"))
        assertTrue(fact.contains(", "))
        assertFalse(fact.contains("Debian 13"))
    }

}
