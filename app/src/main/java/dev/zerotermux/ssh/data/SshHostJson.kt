package dev.zerotermux.ssh.data

import dev.zerotermux.ssh.HostKey
import dev.zerotermux.ssh.RemoteSystem
import dev.zerotermux.ssh.SshHost
import dev.zerotermux.ssh.readSshAuthentication
import org.json.JSONArray
import org.json.JSONObject

/**
 * The saved-hosts JSON the SSH backends read and write. Example hosts (`example-` ids) never
 * reach it; the real backend's file may also carry hosts the prototype's mock backend saved,
 * which is why the format matches what [MockSshBackend] used to persist.
 */
internal object SshHostJson {

    fun encode(hosts: List<SshHost>): String {
        val data = JSONArray()
        hosts.forEach { entry ->
            data.put(
                JSONObject()
                    .put("id", entry.id)
                    .put("name", entry.name)
                    .put("address", entry.address)
                    .put("username", entry.username)
                    .put("port", entry.port)
                    .put("authentication", entry.authentication.method.name)
                    .put("keyId", entry.authentication.keyId)
                    .put("systemId", entry.system?.id)
                    .put("systemName", entry.system?.prettyName)
                    .put("lastConnectedAt", entry.lastConnectedAt ?: JSONObject.NULL)
                    .put("hostKeyAlgorithm", entry.hostKey?.algorithm)
                    .put("hostKeyFingerprint", entry.hostKey?.fingerprint),
            )
        }
        return data.toString()
    }

    fun decode(text: String?): List<SshHost> {
        val data = runCatching { JSONArray(text ?: "[]") }.getOrNull() ?: return emptyList()
        return (0 until data.length()).mapNotNull { index ->
            val entry = data.optJSONObject(index) ?: return@mapNotNull null
            val id = entry.optString("id")
            val address = entry.optString("address")
            val username = entry.optString("username")
            val port = entry.optInt("port")
            if (id.isBlank() || address.isBlank() || username.isBlank() || port !in 1..65535) {
                return@mapNotNull null
            }
            SshHost(
                id,
                entry.optString("name", address),
                address,
                username,
                port,
                readSshAuthentication(
                    entry.optString("authentication"),
                    // Example keys exist only while mock data is on; a saved reference is dead.
                    entry.optString("keyId").takeUnless { it.startsWith(RealSshBackend.EXAMPLE_PREFIX) },
                ),
                system = entry.optString("systemId").takeIf { it.isNotBlank() }
                    ?.let { RemoteSystem(it, entry.optString("systemName", it)) },
                lastConnectedAt = entry.optLong("lastConnectedAt", 0L).takeIf { it > 0L },
                hostKey = entry.optString("hostKeyFingerprint").takeIf { it.isNotBlank() }
                    ?.let { HostKey(entry.optString("hostKeyAlgorithm"), it) },
            )
        }
    }
}
