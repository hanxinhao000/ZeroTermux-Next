package dev.zerotermux.app

import android.content.Context
import dev.zerotermux.access.data.McpServiceStore
import dev.zerotermux.access.data.RemoteAccessStore
import dev.zerotermux.ai.data.AiKeyStore
import dev.zerotermux.fullbackup.data.ExportedSecrets
import dev.zerotermux.fullbackup.data.FullBackupSecretsCodec
import dev.zerotermux.fullbackup.data.KeyMatch
import dev.zerotermux.fullbackup.data.PathStep
import dev.zerotermux.fullbackup.data.PreferencesSecretStores
import dev.zerotermux.fullbackup.data.RebindResult
import dev.zerotermux.fullbackup.data.SecretLocation
import dev.zerotermux.fullbackup.data.SecretSealer
import dev.zerotermux.plugins.data.AndroidPluginSecrets
import dev.zerotermux.ssh.data.AndroidKeyStoreSealer
import dev.zerotermux.ssh.data.SshKeyStore
import dev.zerotermux.sync.data.AndroidSyncSecrets

/**
 * Every place the app keeps data sealed with an Android Keystore key. A new use of
 * [AndroidKeyStoreSealer] must be listed here or its data would be lost when a full data
 * package is imported on another device; `FullBackupSecretsTest` fails when one is missing.
 */
internal object FullBackupSecretLocations {
    val all: List<SecretLocation> = listOf(
        // Sealed private key material inside each entry of the key list.
        SecretLocation(
            prefs = SshKeyStore.PREFERENCES_NAME,
            alias = AndroidKeyStoreSealer.DEFAULT_ALIAS,
            keys = KeyMatch.Exact(SshKeyStore.PREFS_KEY),
            path = listOf(PathStep.Each, PathStep.Field(SshKeyStore.SEALED_FIELD)),
        ),
        SecretLocation(
            prefs = AiKeyStore.PREFERENCES_NAME,
            alias = AiKeyStore.AI_KEY_ALIAS,
            keys = KeyMatch.Exact(AiKeyStore.PREF_KEY),
        ),
        // One token per MCP service.
        SecretLocation(
            prefs = McpServiceStore.PREFERENCES_NAME,
            alias = McpServiceStore.TOKEN_ALIAS,
            keys = KeyMatch.Exact(McpServiceStore.KEY_SERVICES),
            path = listOf(PathStep.Each, PathStep.Field(McpServiceStore.TOKEN_FIELD)),
        ),
        // The uploaded or generated TLS private key inside the certificate object.
        SecretLocation(
            prefs = RemoteAccessStore.PREFERENCES_NAME,
            alias = RemoteAccessStore.KEY_ALIAS,
            keys = KeyMatch.Exact(RemoteAccessStore.KEY_CONFIG),
            path = listOf(
                PathStep.Field(RemoteAccessStore.CERTIFICATE_FIELD),
                PathStep.Field(RemoteAccessStore.CERTIFICATE_KEY_FIELD),
            ),
        ),
        SecretLocation(
            prefs = AndroidPluginSecrets.PREFERENCES,
            alias = AndroidPluginSecrets.SECRETS_ALIAS,
            keys = KeyMatch.Every,
        ),
        SecretLocation(
            prefs = AndroidSyncSecrets.PREFERENCES,
            alias = AndroidSyncSecrets.ALIAS,
            keys = KeyMatch.Prefix(AndroidSyncSecrets.KEY_PREFIX),
        ),
    )
}

/** The full data package's handling of Keystore-sealed secrets on this device. */
internal object FullBackupSecrets {
    /** Opens every sealed secret into one plaintext document; zero [ExportedSecrets.json] after use. */
    fun export(context: Context): ExportedSecrets = codec(context).export()

    /**
     * Seals the document's secrets again with this device's keys. The running stores keep the
     * old values in memory, so the app must restart afterwards.
     *
     * @throws dev.zerotermux.fullbackup.data.SecretsDocumentException when [json] is not a
     * secrets document this app reads.
     */
    fun rebind(context: Context, json: ByteArray): RebindResult = codec(context).rebind(json)

    private fun codec(context: Context): FullBackupSecretsCodec {
        val stores = PreferencesSecretStores(context)
        return FullBackupSecretsCodec(
            locations = FullBackupSecretLocations.all,
            stores = stores::open,
            sealers = { alias -> KeystoreSecretSealer(AndroidKeyStoreSealer(alias)) },
        )
    }

    private class KeystoreSecretSealer(private val sealer: AndroidKeyStoreSealer) : SecretSealer {
        override fun seal(plain: ByteArray): ByteArray = sealer.seal(plain)
        override fun open(sealed: ByteArray): ByteArray = sealer.open(sealed)
    }
}
