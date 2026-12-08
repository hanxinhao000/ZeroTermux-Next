package dev.zerotermux.sync

import dev.zerotermux.settings.AppLanguage
import dev.zerotermux.settings.AppearanceSettings
import dev.zerotermux.settings.NavigationSettings
import dev.zerotermux.ssh.SshKey

/**
 * The app configuration one sync run carries. Every section is optional so the format can grow:
 * a section left null is simply absent from the file and never touched on apply. SSH hosts and
 * runtime profiles travel as the same JSON arrays their stores persist; plugins carry only what
 * a second device can honor — the manifest version and the enabled flag — because installed
 * files and per-environment choices stay local.
 */
internal data class SyncAppConfig(
    val sshHostsJson: String? = null,
    val runtimeProfilesJson: String? = null,
    val plugins: List<SyncPluginEntry>? = null,
    val appearance: AppearanceSettings? = null,
    val navigation: NavigationSettings? = null,
    val language: AppLanguage? = null,
)

internal data class SyncPluginEntry(val id: String, val version: String, val enabled: Boolean)

/**
 * One SSH private key for sync: the public [key] record plus [material], the store's sealed-inner
 * payload (a key passphrase's own protection layer stays inside it). Security keys never appear —
 * their private half lives on the token.
 */
internal data class SyncKeyMaterial(val key: SshKey, val material: ByteArray)
