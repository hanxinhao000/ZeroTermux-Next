package dev.zerotermux.ssh.data

import dev.zerotermux.ssh.HostKey
import dev.zerotermux.ssh.RemoteSystem
import dev.zerotermux.ssh.SshAuthMethod
import dev.zerotermux.ssh.SshAuthentication
import dev.zerotermux.ssh.SshHost
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Round-trips the saved-hosts JSON the real backend persists and the mock used to write. */
class SshHostJsonTest {

    private fun host() = SshHost(
        id = "h1",
        name = "NAS",
        address = "nas.local",
        username = "admin",
        port = 2222,
        authentication = SshAuthentication(SshAuthMethod.Key, "key-1"),
        system = RemoteSystem("debian", "Debian GNU/Linux 12"),
        lastConnectedAt = 1_700_000_000_000L,
        hostKey = HostKey("ED25519", "SHA256:abc"),
    )

    @Test
    fun `encode then decode preserves every field`() {
        val decoded = SshHostJson.decode(SshHostJson.encode(listOf(host())))
        assertEquals(listOf(host()), decoded)
    }

    @Test
    fun `a host without optional fields decodes with nulls`() {
        val bare = SshHost("h2", "router", "192.168.1.1", "root", 22)
        val decoded = SshHostJson.decode(SshHostJson.encode(listOf(bare)))
        assertEquals(listOf(bare), decoded)
    }

    @Test
    fun `decode tolerates missing and malformed entries`() {
        assertEquals(emptyList<SshHost>(), SshHostJson.decode(null))
        assertEquals(emptyList<SshHost>(), SshHostJson.decode("not json"))
        val mixed = """
            [
              {"id":"ok","name":"ok","address":"a","username":"u","port":22,
               "authentication":"Password","systemId":"","systemName":"",
               "lastConnectedAt":0,"hostKeyAlgorithm":"","hostKeyFingerprint":""},
              {"id":"","address":"a","username":"u","port":22},
              {"id":"bad-port","address":"a","username":"u","port":70000},
              "junk"
            ]
        """.trimIndent()
        val decoded = SshHostJson.decode(mixed)
        assertEquals(1, decoded.size)
        assertEquals("ok", decoded.single().id)
        assertNull(decoded.single().system)
        assertNull(decoded.single().lastConnectedAt)
        assertNull(decoded.single().hostKey)
        // Unknown auth methods and key ids degrade to password sign-in without a key.
        assertEquals(SshAuthMethod.Password, decoded.single().authentication.method)
        assertNull(decoded.single().authentication.keyId)
    }

    @Test
    fun `a saved key id and method survive the round trip`() {
        val decoded = SshHostJson.decode(SshHostJson.encode(listOf(host()))).single()
        assertEquals(SshAuthMethod.Key, decoded.authentication.method)
        assertEquals("key-1", decoded.authentication.keyId)
    }

    @Test
    fun `an example key id decodes as no key`() {
        // Example SSH keys only exist while mock data is on; a saved reference to one is dead.
        val json = """
            [{"id":"h1","name":"n","address":"a","username":"u","port":22,
              "authentication":"Key","keyId":"example-key-1","systemId":"","systemName":"",
              "lastConnectedAt":0,"hostKeyAlgorithm":"","hostKeyFingerprint":""}]
        """.trimIndent()
        val decoded = SshHostJson.decode(json).single()
        assertNull(decoded.authentication.keyId)
    }
}
