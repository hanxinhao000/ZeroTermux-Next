package dev.zerotermux.ssh.data

import dev.zerotermux.ssh.SshHost
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The persisted SSH host list: the state flow the UI reads and the JSON in preferences.
 * Every write goes through [update], which applies its change to the latest list inside one
 * atomic step — callers on the main thread, connector callbacks and Default must not lose
 * each other's edits to a read-modify-write race.
 *
 * Hosts the prototype's mock backend saved under its own storage migrate here once, on the
 * first read; afterwards the mock keeps only its in-memory example hosts.
 */
internal class SshHostStore(
    private val storage: KeyValueStorage,
    private val legacyStorage: KeyValueStorage,
) {
    private val state = MutableStateFlow(readHosts())
    private val lock = Any()

    /** The hosts as last read or written; safe to read from any thread. */
    val hosts: StateFlow<List<SshHost>> = state.asStateFlow()

    /** Applies [change] to the latest list atomically and persists the result. */
    fun update(change: (List<SshHost>) -> List<SshHost>) {
        // A lock, not StateFlow.update: the persist must land inside the same atomic step as
        // the state write, or a losing CAS retry could store a list the flow never published.
        synchronized(lock) {
            val updated = change(state.value)
            if (updated != state.value) {
                state.value = updated
                storage.putString(KEY_HOSTS, SshHostJson.encode(updated))
            }
        }
    }

    /**
     * Points [hostId]'s key sign-in at [keyId]: when a fallback key was the one the server
     * accepted, it becomes the host's key so later connects try it first.
     */
    fun adoptKey(hostId: String, keyId: String) {
        update { list ->
            list.map {
                if (it.id == hostId && it.authentication.keyId != keyId) {
                    it.copy(authentication = it.authentication.copy(keyId = keyId))
                } else {
                    it
                }
            }
        }
    }

    private fun readHosts(): List<SshHost> {
        val saved = storage.getString(KEY_HOSTS)
        if (!saved.isNullOrBlank()) return SshHostJson.decode(saved)
        return migrateLegacyHosts()
    }

    private fun migrateLegacyHosts(): List<SshHost> {
        val hosts = SshHostJson.decode(legacyStorage.getString(KEY_HOSTS))
            .filterNot { it.id.startsWith(EXAMPLE_PREFIX) }
            // The mock's host keys were fabricated for the prototype; carrying them over would
            // make the first real connection report a changed key instead of first trust.
            .map { it.copy(hostKey = null) }
        if (hosts.isEmpty()) return emptyList()
        storage.putString(KEY_HOSTS, SshHostJson.encode(hosts))
        return hosts
    }

    companion object {
        /** The preferences file the host list persists to. */
        const val PREFERENCES_NAME = "ssh_hosts"

        /** The prototype mock's own preferences file, read once for migration. */
        const val LEGACY_PREFERENCES = "mock_ssh"

        private const val KEY_HOSTS = "hosts"
        private const val EXAMPLE_PREFIX = "example-"
    }
}
