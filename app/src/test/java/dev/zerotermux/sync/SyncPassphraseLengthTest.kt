package dev.zerotermux.sync

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncPassphraseLengthTest {
    @Test
    fun eightCharactersAreEnoughAndSevenAreNot() {
        assertTrue(syncPassphraseLongEnough("abcdefgh"))
        assertFalse(syncPassphraseLongEnough("abcdefg"))
    }

    @Test
    fun charactersAreCountedAsTypedNotAsUtf16Units() {
        // Four emoji are eight UTF-16 units but four characters.
        assertFalse(syncPassphraseLongEnough("\uD83D\uDD11\uD83D\uDD11\uD83D\uDD11\uD83D\uDD11"))
        assertTrue(syncPassphraseLongEnough("口令口令口令口令"))
    }
}
