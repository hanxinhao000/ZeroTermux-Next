package dev.zerotermux.ssh

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * What the auth-method and add-key pickers offer: security-key sign-in and registration have
 * no real implementation, so they exist only where the mock can run them.
 */
class SshAuthenticationTest {

    @Test
    fun `security key method is offered only where it can run`() {
        assertEquals(
            listOf(SshAuthMethod.Password, SshAuthMethod.Key),
            offeredAuthMethods(securityKeyAuth = false, current = SshAuthMethod.Password),
        )
        assertEquals(
            SshAuthMethod.entries.toList(),
            offeredAuthMethods(securityKeyAuth = true, current = SshAuthMethod.Password),
        )
    }

    @Test
    fun `a saved security key method stays listed so it can be changed away from`() {
        val methods = offeredAuthMethods(securityKeyAuth = false, current = SshAuthMethod.SecurityKey)
        assertEquals(SshAuthMethod.SecurityKey, methods.last())
        assertEquals(3, methods.size)
    }

    @Test
    fun `key requests hide security key registration unless examples are on`() {
        assertEquals(
            listOf(KeyRequest.Generate, KeyRequest.Import),
            offeredKeyRequests(showExamples = false),
        )
        assertEquals(KeyRequest.entries.toList(), offeredKeyRequests(showExamples = true))
    }
}
