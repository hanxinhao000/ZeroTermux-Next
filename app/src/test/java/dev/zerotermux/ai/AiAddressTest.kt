package dev.zerotermux.ai

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Which service addresses the assistant accepts: https everywhere, http only on loopback. */
class AiAddressTest {

    @Test
    fun httpsAddressesPass() {
        assertTrue(isValidAiAddress("https://api.openai.com/v1"))
        assertTrue(isValidAiAddress("HTTPS://LLM.EXAMPLE.COM:8443/v1"))
        assertTrue(isValidAiAddress("https://[::1]:8443/v1"))
    }

    @Test
    fun httpOnlyPassesOnLoopback() {
        assertTrue(isValidAiAddress("http://localhost:8080/v1"))
        assertTrue(isValidAiAddress("http://127.0.0.1:8080/v1"))
        assertTrue(isValidAiAddress("http://[::1]:8080/v1"))
        assertFalse(isValidAiAddress("http://192.168.1.10:8080/v1"))
        assertFalse(isValidAiAddress("http://example.com/v1"))
        assertFalse(isValidAiAddress("http://localhost.evil.com/v1"))
    }

    @Test
    fun otherSchemesAndJunkFail() {
        assertFalse(isValidAiAddress("ftp://files.example.com"))
        assertFalse(isValidAiAddress("api.openai.com/v1"))
        assertFalse(isValidAiAddress(""))
        assertFalse(isValidAiAddress("https://"))
        assertFalse(isValidAiAddress("javascript:alert(1)"))
    }
}
