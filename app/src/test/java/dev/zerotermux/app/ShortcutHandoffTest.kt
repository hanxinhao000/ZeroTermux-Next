package dev.zerotermux.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.UUID

class ShortcutHandoffTest {
    @Test
    fun `an issued request comes back exactly once`() {
        val request = ShortcutRequest(ShortcutAction.Ssh, hostId = "host-1")
        val token = ShortcutHandoff.issue(request)

        assertEquals(request, ShortcutHandoff.consume(token))
        // A redelivered intent finds its token spent and fires nothing.
        assertNull(ShortcutHandoff.consume(token))
    }

    @Test
    fun `a token nobody issued resolves to nothing`() {
        val request = ShortcutRequest(ShortcutAction.Repair)
        val token = ShortcutHandoff.issue(request)

        assertNull(ShortcutHandoff.consume(UUID.randomUUID().toString()))
        assertEquals(request, ShortcutHandoff.consume(token))
    }

    @Test
    fun `a missing token resolves to nothing`() {
        assertNull(ShortcutHandoff.consume(null))
        assertNull(ShortcutHandoff.consume(""))
    }

    @Test
    fun `each issued token names only its own request`() {
        val repairToken = ShortcutHandoff.issue(ShortcutRequest(ShortcutAction.Repair))
        val sshToken = ShortcutHandoff.issue(ShortcutRequest(ShortcutAction.Ssh, hostId = "host-2"))

        assertEquals(ShortcutAction.Repair, ShortcutHandoff.consume(repairToken)?.action)
        assertEquals(ShortcutAction.Ssh, ShortcutHandoff.consume(sshToken)?.action)
        assertNull(ShortcutHandoff.consume(repairToken))
        assertNull(ShortcutHandoff.consume(sshToken))
    }
}
