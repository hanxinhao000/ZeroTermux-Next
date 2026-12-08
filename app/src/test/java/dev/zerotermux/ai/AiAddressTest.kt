package dev.zerotermux.ai

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Which service addresses the assistant accepts: https everywhere, http only on local networks. */
class AiAddressTest {

    @Test
    fun httpsAddressesPass() {
        assertTrue(isValidAiAddress("https://api.openai.com/v1"))
        assertTrue(isValidAiAddress("HTTPS://LLM.EXAMPLE.COM:8443/v1"))
        assertTrue(isValidAiAddress("https://[::1]:8443/v1"))
    }

    @Test
    fun httpPassesOnLoopbackAndLocalNetworks() {
        assertTrue(isValidAiAddress("http://localhost:8080/v1"))
        assertTrue(isValidAiAddress("http://127.0.0.1:8080/v1"))
        assertTrue(isValidAiAddress("http://[::1]:8080/v1"))
        assertTrue(isValidAiAddress("http://192.168.1.10:11434/v1"))
        assertTrue(isValidAiAddress("http://10.0.0.5/v1"))
        assertTrue(isValidAiAddress("http://172.16.0.1/v1"))
        assertTrue(isValidAiAddress("http://172.31.255.254/v1"))
        assertTrue(isValidAiAddress("http://169.254.1.1/v1"))
        assertTrue(isValidAiAddress("http://[fd12:3456::1]:11434/v1"))
        assertTrue(isValidAiAddress("http://[fe80::1]/v1"))
    }

    @Test
    fun httpFailsForPublicAddressesAndNames() {
        assertFalse(isValidAiAddress("http://8.8.8.8/v1"))
        assertFalse(isValidAiAddress("http://172.32.0.1/v1"))
        assertFalse(isValidAiAddress("http://11.0.0.1/v1"))
        assertFalse(isValidAiAddress("http://[2001:db8::1]/v1"))
        // Names can resolve anywhere, so none but localhost may use http.
        assertFalse(isValidAiAddress("http://example.com/v1"))
        assertFalse(isValidAiAddress("http://nas.local/v1"))
        assertFalse(isValidAiAddress("http://localhost.evil.com/v1"))
        assertFalse(isValidAiAddress("http://192.168.1.10.evil.com/v1"))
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
