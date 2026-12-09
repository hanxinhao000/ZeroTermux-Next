package dev.zerotermux.sync.data

import dev.zerotermux.common.ThemeColor
import dev.zerotermux.common.ThemeMode
import dev.zerotermux.settings.AppLanguage
import dev.zerotermux.settings.AppearanceSettings
import dev.zerotermux.ssh.SshKey
import dev.zerotermux.ssh.SshKeyOrigin
import dev.zerotermux.ssh.SshKeyType
import dev.zerotermux.sync.SyncAppConfig
import dev.zerotermux.sync.SyncConflictChoice
import dev.zerotermux.sync.SyncKeyMaterial
import dev.zerotermux.sync.SyncPluginEntry
import dev.zerotermux.sync.SyncSection
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The three-way merge's decision table: which side wins per item when local, remote and the
 * baseline disagree, and when an item becomes a conflict the person resolves.
 */
class SyncMergeTest {

    // ---- helpers ----

    private fun hostsJson(vararg entries: String): String =
        JSONArray(entries.map { JSONObject(it) }).toString()

    private fun host(id: String, name: String = id, address: String = "10.0.0.$id"): String =
        """{"id":"$id","name":"$name","address":"$address"}"""

    private fun hostIds(json: String?): List<String> {
        val array = JSONArray(json)
        return (0 until array.length()).map { array.getJSONObject(it).getString("id") }
    }

    private fun sshKey(id: String, name: String = id): SshKey = SshKey(
        id = id, name = name, type = SshKeyType.Ed25519, origin = SshKeyOrigin.Imported,
        passphrase = false, pin = false, createdAt = 0L, blob = "blob-$id",
    )

    private fun keyMaterial(id: String, seed: String = ""): SyncKeyMaterial =
        SyncKeyMaterial(sshKey(id), "material-$id$seed".toByteArray())

    private val appearanceA = AppearanceSettings(ThemeMode.Light, ThemeColor.Blue)
    private val appearanceB = AppearanceSettings(ThemeMode.Dark, ThemeColor.Green)

    private fun config(
        hosts: String? = null,
        plugins: List<SyncPluginEntry>? = null,
        appearance: AppearanceSettings? = null,
        language: AppLanguage? = null,
    ) = SyncAppConfig(
        sshHostsJson = hosts,
        plugins = plugins,
        appearance = appearance,
        language = language,
    )

    // ---- first sync: no baseline ----

    @Test
    fun `first sync identical sides produce nothing`() {
        val c = config(hosts = hostsJson(host("h1")), appearance = appearanceA)
        val merge = SyncMerge.mergeConfig(null, c, c)
        assertTrue(merge.conflicts.isEmpty())
        val out = merge.config { SyncConflictChoice.Local }
        assertEquals(listOf("h1"), hostIds(out.sshHostsJson))
        assertEquals(appearanceA, out.appearance)
    }

    @Test
    fun `first sync remote-only content flows in`() {
        val local = config(hosts = hostsJson(host("h1")))
        val remote = config(hosts = hostsJson(host("h1"), host("h2")))
        val merge = SyncMerge.mergeConfig(null, local, remote)
        assertTrue(merge.conflicts.isEmpty())
        assertEquals(listOf("h1", "h2"), hostIds(merge.config { SyncConflictChoice.Local }.sshHostsJson))
    }

    @Test
    fun `first sync local-only content flows out`() {
        val local = config(hosts = hostsJson(host("h1"), host("h2")))
        val remote = config(hosts = hostsJson(host("h1")))
        val merge = SyncMerge.mergeConfig(null, local, remote)
        assertTrue(merge.conflicts.isEmpty())
        assertEquals(listOf("h1", "h2"), hostIds(merge.config { SyncConflictChoice.Local }.sshHostsJson))
    }

    @Test
    fun `first sync different items on both sides both survive`() {
        val local = config(hosts = hostsJson(host("h1"), host("h2")))
        val remote = config(hosts = hostsJson(host("h1"), host("h3")))
        val merge = SyncMerge.mergeConfig(null, local, remote)
        assertTrue(merge.conflicts.isEmpty())
        // Local order first, then the remote-only addition.
        assertEquals(listOf("h1", "h2", "h3"), hostIds(merge.config { SyncConflictChoice.Local }.sshHostsJson))
    }

    // ---- single-side changes since the baseline ----

    @Test
    fun `local-only change wins over an unchanged remote`() {
        val base = config(hosts = hostsJson(host("h1", name = "old")))
        val local = config(hosts = hostsJson(host("h1", name = "new")))
        val merge = SyncMerge.mergeConfig(base, local, base)
        assertTrue(merge.conflicts.isEmpty())
        val out = merge.config { SyncConflictChoice.Remote }
        assertEquals("new", JSONObject(JSONArray(out.sshHostsJson).getJSONObject(0).toString()).getString("name"))
    }

    @Test
    fun `remote-only change wins over an unchanged local`() {
        val base = config(hosts = hostsJson(host("h1", name = "old")))
        val remote = config(hosts = hostsJson(host("h1", name = "new")))
        val merge = SyncMerge.mergeConfig(base, base, remote)
        assertTrue(merge.conflicts.isEmpty())
        val out = merge.config { SyncConflictChoice.Local }
        assertEquals("new", JSONObject(JSONArray(out.sshHostsJson).getJSONObject(0).toString()).getString("name"))
    }

    @Test
    fun `a side that did not change never loses the other side's edit`() {
        // Local renamed h1; remote added h2 and kept h1 untouched.
        val base = config(hosts = hostsJson(host("h1", name = "old")))
        val local = config(hosts = hostsJson(host("h1", name = "new")))
        val remote = config(hosts = hostsJson(host("h1", name = "old"), host("h2")))
        val merge = SyncMerge.mergeConfig(base, local, remote)
        assertTrue(merge.conflicts.isEmpty())
        assertEquals(listOf("h1", "h2"), hostIds(merge.config { SyncConflictChoice.Local }.sshHostsJson))
    }

    // ---- both sides changed the same item ----

    @Test
    fun `the same item changed differently on both sides is a conflict`() {
        val base = config(hosts = hostsJson(host("h1", name = "old")))
        val local = config(hosts = hostsJson(host("h1", name = "local")))
        val remote = config(hosts = hostsJson(host("h1", name = "remote")))
        val merge = SyncMerge.mergeConfig(base, local, remote)
        assertEquals(1, merge.conflicts.size)
        assertEquals("hosts:h1", merge.conflicts[0].key)
        assertEquals(SyncSection.Hosts, merge.conflicts[0].section)
        assertEquals("local", merge.conflicts[0].name)
    }

    @Test
    fun `conflict resolution picks the chosen side`() {
        val base = config(hosts = hostsJson(host("h1", name = "old")))
        val local = config(hosts = hostsJson(host("h1", name = "local")))
        val remote = config(hosts = hostsJson(host("h1", name = "remote")))
        val merge = SyncMerge.mergeConfig(base, local, remote)

        val localWins = merge.config { SyncConflictChoice.Local }
        assertEquals("local", JSONObject(JSONArray(localWins.sshHostsJson).getJSONObject(0).toString()).getString("name"))
        val remoteWins = merge.config { SyncConflictChoice.Remote }
        assertEquals("remote", JSONObject(JSONArray(remoteWins.sshHostsJson).getJSONObject(0).toString()).getString("name"))
    }

    // ---- delete vs edit ----

    @Test
    fun `a delete against an unchanged side wins silently`() {
        val base = config(hosts = hostsJson(host("h1"), host("h2")))
        val local = config(hosts = hostsJson(host("h1")))
        val merge = SyncMerge.mergeConfig(base, local, base)
        assertTrue(merge.conflicts.isEmpty())
        assertEquals(listOf("h1"), hostIds(merge.config { SyncConflictChoice.Local }.sshHostsJson))
    }

    @Test
    fun `a delete against an edit on the other side is a conflict`() {
        val base = config(hosts = hostsJson(host("h1", name = "old")))
        val local = config(hosts = null)
        val remote = config(hosts = hostsJson(host("h1", name = "new")))
        val merge = SyncMerge.mergeConfig(base, local, remote)
        assertEquals(1, merge.conflicts.size)
        val conflict = merge.conflicts[0]
        assertTrue(conflict.localDeleted)
        assertEquals(false, conflict.remoteDeleted)
        // Keeping local deletes the host; keeping remote keeps the edited one.
        val deleted = merge.config { SyncConflictChoice.Local }
        assertTrue(hostIds(deleted.sshHostsJson).isEmpty())
        val kept = merge.config { SyncConflictChoice.Remote }
        assertEquals(listOf("h1"), hostIds(kept.sshHostsJson))
    }

    @Test
    fun `both sides deleting the same item is not a conflict`() {
        val base = config(hosts = hostsJson(host("h1")))
        val merge = SyncMerge.mergeConfig(base, config(), config())
        assertTrue(merge.conflicts.isEmpty())
        assertTrue(hostIds(merge.config { SyncConflictChoice.Local }.sshHostsJson).isEmpty())
    }

    // ---- settings scalars ----

    @Test
    fun `a settings section is one merge item`() {
        val base = config(appearance = appearanceA)
        val local = config(appearance = appearanceB)
        val merge = SyncMerge.mergeConfig(base, local, base)
        assertTrue(merge.conflicts.isEmpty())
        assertEquals(appearanceB, merge.config { SyncConflictChoice.Local }.appearance)
    }

    @Test
    fun `settings changed differently on both sides conflict`() {
        val appearanceC = AppearanceSettings(ThemeMode.System, ThemeColor.Terracotta)
        val base = config(appearance = appearanceA, language = AppLanguage.System)
        val local = config(appearance = appearanceB, language = AppLanguage.System)
        val remote = config(appearance = appearanceC, language = AppLanguage.Chinese)
        val merge = SyncMerge.mergeConfig(base, local, remote)
        // Appearance conflicts; language only changed remotely and flows in cleanly.
        assertEquals(1, merge.conflicts.size)
        assertEquals(SyncSection.Settings, merge.conflicts[0].section)
        val out = merge.config { SyncConflictChoice.Local }
        assertEquals(appearanceB, out.appearance)
        assertEquals(AppLanguage.Chinese, out.language)
    }

    // ---- plugins ----

    @Test
    fun `plugins merge by id`() {
        val base = config(plugins = listOf(SyncPluginEntry("p1", "1.0", true)))
        val local = config(plugins = listOf(SyncPluginEntry("p1", "1.0", true), SyncPluginEntry("p2", "2.0", false)))
        val remote = config(plugins = listOf(SyncPluginEntry("p1", "1.0", false)))
        val merge = SyncMerge.mergeConfig(base, local, remote)
        // p1 changed only remotely, p2 only locally: both apply.
        assertTrue(merge.conflicts.isEmpty())
        val out = merge.config { SyncConflictChoice.Local }.plugins!!
        assertEquals(setOf("p1" to false, "p2" to false), out.map { it.id to it.enabled }.toSet())
    }

    // ---- keys ----

    @Test
    fun `keys merge adds from both sides`() {
        val base = mapOf("k1" to "fp1")
        val local = listOf(keyMaterial("k1", "a"), keyMaterial("k2", "a"))
        val remote = listOf(keyMaterial("k1", "a"), keyMaterial("k3", "a"))
        val merge = SyncMerge.mergeKeys(base, local, remote)
        assertTrue(merge.conflicts.isEmpty())
        val fps = merge.fingerprints { SyncConflictChoice.Local }
        assertEquals(setOf("k1", "k2", "k3"), fps.keys)
    }

    @Test
    fun `the same key re-sealed differently on both sides conflicts`() {
        val k1Local = keyMaterial("k1", "local")
        val k1Remote = keyMaterial("k1", "remote")
        val base = mapOf("k1" to SyncFileCodec.keyFingerprint(keyMaterial("k1", "base")))
        val merge = SyncMerge.mergeKeys(
            base,
            listOf(k1Local),
            listOf(k1Remote),
        )
        assertEquals(1, merge.conflicts.size)
        assertEquals(SyncSection.Keys, merge.conflicts[0].section)
        val keys = merge.keys { SyncConflictChoice.Remote }
        assertEquals(SyncFileCodec.keyFingerprint(k1Remote), SyncFileCodec.keyFingerprint(keys.single()))
    }

    @Test
    fun `an absent remote keys file claims the baseline`() {
        val base = mapOf("k1" to SyncFileCodec.keyFingerprint(keyMaterial("k1", "a")))
        val merge = SyncMerge.mergeKeys(base, listOf(keyMaterial("k1", "a")), null)
        assertTrue(merge.conflicts.isEmpty())
        assertEquals(setOf("k1"), merge.fingerprints { SyncConflictChoice.Local }.keys)
    }

    @Test
    fun `a local key delete against an unchanged remote deletes it`() {
        val material = keyMaterial("k1", "a")
        val fp = SyncFileCodec.keyFingerprint(material)
        val merge = SyncMerge.mergeKeys(mapOf("k1" to fp), emptyList(), listOf(material))
        assertTrue(merge.conflicts.isEmpty())
        assertTrue(merge.fingerprints { SyncConflictChoice.Local }.isEmpty())
    }

    @Test
    fun `a local key delete against a remote edit conflicts`() {
        val baseFp = SyncFileCodec.keyFingerprint(keyMaterial("k1", "base"))
        val remoteMaterial = keyMaterial("k1", "remote")
        val merge = SyncMerge.mergeKeys(mapOf("k1" to baseFp), emptyList(), listOf(remoteMaterial))
        assertEquals(1, merge.conflicts.size)
        assertTrue(merge.conflicts[0].localDeleted)
        val kept = merge.keys { SyncConflictChoice.Remote }
        assertEquals(1, kept.size)
    }
}
