package dev.zerotermux.plugins.data.js

import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class JsEnginesTest {
    @Test
    fun aLoneCallIsBlamedWhenTheEngineEnds() {
        assertSame(JsAnswer.Crashed, answerForEndedEngine(1))
    }

    @Test
    fun noOneIsBlamedWhenSeveralScriptsWereRunning() {
        assertNull(answerForEndedEngine(2))
        assertNull(answerForEndedEngine(5))
    }

    @Test
    fun nothingInFlightBlamesNoOne() {
        assertNull(answerForEndedEngine(0))
    }
}
