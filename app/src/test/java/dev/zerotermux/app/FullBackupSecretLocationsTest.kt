package dev.zerotermux.app

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Guards the catalog of Keystore-sealed data: the aliases are what old devices' data is bound
 * to, and a new sealer use that is not listed would silently lose its data on import.
 */
class FullBackupSecretLocationsTest {
    @Test
    fun `the catalog lists the aliases and preferences files of the stored data`() {
        val listed = FullBackupSecretLocations.all.associate { it.alias to it.prefs }
        assertEquals(
            mapOf(
                "dev.zerotermux.ssh.key-material" to "ssh_keys",
                "dev.zerotermux.ai.api-key" to "ai",
                "dev.zerotermux.access.mcp-tokens" to "access_mcp",
                "dev.zerotermux.access.remote-key" to "access_remote",
                "dev.zerotermux.plugins.secrets" to "plugin_secrets",
                "dev.zerotermux.sync.secrets" to "sync_secrets",
            ),
            listed,
        )
    }

    @Test
    fun `every location has its own alias`() {
        val aliases = FullBackupSecretLocations.all.map { it.alias }
        assertEquals(aliases.size, aliases.toSet().size)
        assertTrue(aliases.all { it.isNotEmpty() })
    }

    @Test
    fun `every source use of the keystore sealer is covered by the catalog`() {
        val sources = File("src/main/java")
        assertTrue("run the tests from the app module: ${sources.absolutePath}", sources.isDirectory)
        val users = sources.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .filter { file -> file.readLines().any { "AndroidKeyStoreSealer(" in it && !it.trimStart().startsWith("*") && !it.contains("class AndroidKeyStoreSealer") } }
            .map { it.name }
            .toSortedSet()
        // Each of these builds a sealer for one catalog entry; a new file here needs a new location.
        // FullBackupStartup is the exception: its sealer carries the secrets across the restart and holds no app data.
        assertEquals(
            sortedSetOf(
                "AiKeyStore.kt", "McpServiceStore.kt", "PrototypeViewModel.kt", "RemoteAccessStore.kt",
                "FullBackupSecrets.kt", "FullBackupStartup.kt", "SshKeyStore.kt", "SyncSecrets.kt",
            ),
            users,
        )
    }
}
