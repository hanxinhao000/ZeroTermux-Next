package dev.zerotermux.sync.data

import dev.zerotermux.environment.data.FakePreferences
import dev.zerotermux.ssh.SshKey
import dev.zerotermux.ssh.SshKeyOrigin
import dev.zerotermux.ssh.SshKeyType
import dev.zerotermux.sync.SyncAppConfig
import dev.zerotermux.sync.SyncConfiguration
import dev.zerotermux.sync.SyncConflictChoice
import dev.zerotermux.sync.SyncConflictRequest
import dev.zerotermux.sync.SyncFailure
import dev.zerotermux.sync.SyncKeyMaterial
import dev.zerotermux.sync.SyncMethod
import dev.zerotermux.sync.SyncOutcome
import dev.zerotermux.sync.targetKey
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * End-to-end runs of [SyncEngine] against in-memory destinations: the baseline is kept per
 * sync target, so a destination never synced before starts from "no baseline" and switching
 * back does not resurrect the baseline of a target that has since been replaced.
 */
class SyncEngineTest {

    private lateinit var root: File
    private lateinit var baselineStore: SyncBaselineStore
    private lateinit var settings: LocalSyncSettings
    private lateinit var engine: SyncEngine

    private val configA = SyncConfiguration(SyncMethod.WebDav, "https://a.example.com/dav")
    private val configB = SyncConfiguration(SyncMethod.WebDav, "https://b.example.com/dav")

    private val remotes = mutableMapOf<String, MemoryStore>()
    private var localConfig = SyncAppConfig()
    private var importedConfig: SyncAppConfig? = null
    private var sawConflicts: SyncConflictRequest? = null
    private var passphrase: String? = null
    private var passphraseRequests = 0
    private var localKeys = emptyList<SyncKeyMaterial>()
    private var importKeysFailure = false

    @Before
    fun setUp() {
        root = Files.createTempDirectory("sync-engine-test").toFile()
        baselineStore = SyncBaselineStore(File(root, "baselines"))
        settings = LocalSyncSettings(FakePreferences(emptyMap()))
        engine = newEngine()
    }

    private fun newEngine() = SyncEngine(
        settings = settings,
        baselineStore = baselineStore,
        snapshotStore = SyncSnapshotStore(File(root, "snapshots")),
        exportConfig = { localConfig },
        importConfig = {
            importedConfig = it
            localConfig = it
        },
        exportKeys = { localKeys },
        importKeys = {
            check(!importKeysFailure)
            localKeys = it
        },
        requestPassphrase = {
            passphraseRequests++
            passphrase
        },
        openStore = { config -> remoteFor(config) },
        openAutoStore = { config -> remoteFor(config) },
        now = { 1_000L },
    )

    @After
    fun tearDown() {
        root.deleteRecursively()
    }

    private fun remoteFor(config: SyncConfiguration): MemoryStore =
        remotes.getOrPut(config.targetKey()) { MemoryStore() }

    private fun baselineFiles(): Int =
        File(root, "baselines").listFiles()?.size ?: 0

    private fun hostsJson(vararg entries: String): String =
        JSONArray(entries.map { JSONObject(it) }).toString()

    private fun host(id: String, name: String = id): String =
        """{"id":"$id","name":"$name","address":"10.0.0.$id"}"""

    private fun hostIds(json: String?): Set<String> {
        val array = JSONArray(json ?: "[]")
        return (0 until array.length()).mapTo(HashSet()) { array.getJSONObject(it).getString("id") }
    }

    private fun config(hostsJson: String?) = SyncAppConfig(sshHostsJson = hostsJson)

    @Test
    fun `wrong restore passphrase still imports the remote configuration`() = runBlocking {
        val previousKeys = listOf(key("local"))
        localKeys = previousKeys
        val remoteConfig = config(hostsJson(host("h1")))
        seedRemote(remoteConfig)
        passphrase = "wrong passphrase"

        restore()

        assertEquals(remoteConfig, importedConfig)
        assertEquals(previousKeys, localKeys)
        assertEquals(SyncOutcome.Failed(SyncFailure.Passphrase), engine.status.value.outcome)
        assertTrue(engine.status.value.keysSkippedForPassphrase)

        passphrase = "correct passphrase"
        restore()
        assertEquals(2, passphraseRequests)
        assertEquals(SyncOutcome.Restored, engine.status.value.outcome)
        assertFalse(engine.status.value.keysSkippedForPassphrase)
        assertEquals(listOf("remote"), localKeys.map { it.key.id })
    }

    @Test
    fun `upload with a formerly valid passphrase leaves both remote files untouched`() = runBlocking {
        settings.save(configA)
        assertNull(engine.setSyncPassphrase("previous passphrase"))
        val envelope = seedRemote()
        localKeys = listOf(key("local"))
        localConfig = config(hostsJson(host("local")))

        assertEquals(SyncOutcome.Failed(SyncFailure.Passphrase), runSync())
        assertArrayEquals(envelope, remoteFor(configA).read(SyncObject.Keys)!!.data)
        assertEquals(SyncAppConfig(), SyncFileCodec.decodeConfig(remoteFor(configA).read(SyncObject.Config)!!.data).config)
    }

    @Test
    fun `setting verifies the remote and rotating re-seals only with the correct old passphrase`() = runBlocking {
        val previous = seedRemote()
        settings.setKeySyncEnabled(false)
        assertEquals(SyncFailure.Passphrase, engine.setSyncPassphrase("wrong passphrase"))
        assertFalse(settings.keySyncEnabled.value)
        assertNull(engine.setSyncPassphrase("correct passphrase"))
        assertEquals(SyncFailure.Passphrase, engine.changeSyncPassphrase("wrong passphrase", "new passphrase"))
        assertArrayEquals(previous, remoteFor(configA).read(SyncObject.Keys)!!.data)

        assertNull(engine.changeSyncPassphrase("correct passphrase", "new passphrase"))
        val updated = remoteFor(configA).read(SyncObject.Keys)!!.data
        assertArrayEquals(SyncCipher.open(previous, "correct passphrase"), SyncCipher.open(updated, "new passphrase"))
        val oldFailure = runCatching { SyncCipher.open(updated, "correct passphrase") }.exceptionOrNull()
        assertEquals(SyncFailure.Passphrase, (oldFailure as SyncException).failure)
        assertEquals(SyncOutcome.Synced, runSync())
        assertEquals(0, passphraseRequests)
    }

    @Test
    fun `the next sync takes remote keys after an incomplete restore even after restart`() = runBlocking {
        val envelope = seedRemote()
        localKeys = listOf(key("stale"))
        passphrase = "correct passphrase"
        importKeysFailure = true
        restore()
        assertEquals(SyncOutcome.Failed(SyncFailure.Local), engine.status.value.outcome)
        assertEquals(listOf("stale"), localKeys.map { it.key.id })

        importKeysFailure = false
        engine = newEngine()
        assertEquals(SyncOutcome.Synced, runSync())
        assertArrayEquals(envelope, remoteFor(configA).read(SyncObject.Keys)!!.data)
        assertEquals(listOf("remote"), localKeys.map { it.key.id })
        assertFalse(baselineStore.read(configA)!!.keyRestorePending)
    }

    @Test
    fun `the next sync never uploads stale keys skipped due to a wrong passphrase`() = runBlocking {
        val envelope = seedRemote()
        localKeys = listOf(key("stale"))
        passphrase = "wrong passphrase"
        restore()

        passphrase = "correct passphrase"
        assertEquals(SyncOutcome.Synced, runSync())
        assertEquals(2, passphraseRequests)
        assertArrayEquals(envelope, remoteFor(configA).read(SyncObject.Keys)!!.data)
        assertEquals(listOf("remote"), localKeys.map { it.key.id })
    }

    private suspend fun restore() {
        withTimeout(5_000) {
            val restored = async { engine.restoreRemote() }
            val confirmed = async {
                engine.plan.filterNotNull().first()
                engine.confirmPlan()
            }
            restored.await()
            confirmed.cancel()
        }
    }

    private suspend fun seedRemote(remoteConfig: SyncAppConfig = SyncAppConfig()): ByteArray {
        settings.save(configA)
        settings.setKeySyncEnabled(true)
        val remote = remoteFor(configA)
        val envelope = SyncCipher.seal(
            SyncFileCodec.encodeKeys(listOf(key("remote"))), "correct passphrase", 1L,
        )
        remote.write(SyncObject.Config, SyncFileCodec.encodeConfig(remoteConfig, 1L), SyncExpectation.Absent)
        remote.write(SyncObject.Keys, envelope, SyncExpectation.Absent)
        return envelope
    }

    private fun key(id: String) = SyncKeyMaterial(
        SshKey(id, id, SshKeyType.Ed25519, SshKeyOrigin.Imported, false, false, 1L, blob = "blob-$id"),
        byteArrayOf(id.length.toByte()),
    )
    /**
     * Runs one manual sync to its end, answering the confirmation or conflict dialog the
     * moment it appears; conflicts are always resolved for the local side.
     */
    private suspend fun runSync(): SyncOutcome = withTimeout(15_000) {
        coroutineScope {
            sawConflicts = null
            val job = async { engine.syncNow() }
            while (!job.isCompleted) {
                engine.plan.value?.let { engine.confirmPlan() }
                engine.conflicts.value?.let { request ->
                    sawConflicts = request
                    engine.resolveConflicts(
                        request.conflicts.associate { it.key to SyncConflictChoice.Local },
                    )
                }
                delay(5)
            }
            job.await()
            engine.status.value.outcome ?: error("the sync ended without an outcome")
        }
    }

    @Test
    fun `the baseline follows the sync target`() = runBlocking {
        localConfig = config(hostsJson(host("h1", name = "one")))
        settings.save(configA)

        // First sync to A uploads and leaves A's baseline behind.
        assertEquals(SyncOutcome.Synced, runSync())
        assertNotNull(remoteFor(configA).read(SyncObject.Config))
        assertNotNull(baselineStore.read(configA))
        assertEquals(1, baselineFiles())

        // The same local config syncs to the empty target B; A's baseline is gone.
        settings.save(configB)
        assertEquals(SyncOutcome.Synced, runSync())
        assertNotNull(remoteFor(configB).read(SyncObject.Config))
        assertNull(baselineStore.read(configA))
        assertNotNull(baselineStore.read(configB))
        assertEquals(1, baselineFiles())

        // Back on A the baseline is gone, so the run merges against an empty one: the same
        // host edited differently on both sides is a first-sync conflict, not a silent win.
        localConfig = config(hostsJson(host("h1", name = "local-edit")))
        settings.save(configA)
        assertEquals(SyncOutcome.Synced, runSync())
        val request = sawConflicts
        assertNotNull(request)
        assertTrue(request!!.conflicts.any { it.key == "hosts:h1" })
        val written = SyncFileCodec.decodeConfig(
            remoteFor(configA).read(SyncObject.Config)!!.data,
        ).config
        assertEquals(setOf("h1"), hostIds(written.sshHostsJson))
        assertEquals(
            "local-edit",
            JSONArray(written.sshHostsJson).getJSONObject(0).getString("name"),
        )
        assertEquals(1, baselineFiles())
    }

    @Test
    fun `a never-synced target with remote content merges against an empty baseline`() = runBlocking {
        // Remote C already holds h2; this device holds h1 and has no baseline for C.
        val configC = SyncConfiguration(SyncMethod.WebDav, "https://c.example.com/dav")
        remoteFor(configC).write(
            SyncObject.Config,
            SyncFileCodec.encodeConfig(
                config(hostsJson(host("h2", name = "remote"))), 1L,
            ),
            SyncExpectation.Absent,
        )
        localConfig = config(hostsJson(host("h1", name = "local")))
        settings.save(configC)

        assertEquals(SyncOutcome.Synced, runSync())
        assertNull(sawConflicts)
        // First-sync merge is a union: the local import and the remote write both carry h1+h2.
        assertEquals(setOf("h1", "h2"), hostIds(importedConfig?.sshHostsJson))
        val written = SyncFileCodec.decodeConfig(
            remoteFor(configC).read(SyncObject.Config)!!.data,
        ).config
        assertEquals(setOf("h1", "h2"), hostIds(written.sshHostsJson))
    }

    /** An in-memory [SyncFileStore]; the version token is a counter, like the real transports'. */
    private class MemoryStore : SyncFileStore {
        private val objects = mutableMapOf<SyncObject, SyncFileRead>()
        private var nextVersion = 0

        override suspend fun stat(obj: SyncObject): SyncFileStat? =
            objects[obj]?.let { SyncFileStat(it.data.size.toLong(), null) }

        override suspend fun read(obj: SyncObject): SyncFileRead? = objects[obj]

        override suspend fun write(obj: SyncObject, data: ByteArray, expect: SyncExpectation) {
            val current = objects[obj]
            val accepted = when (expect) {
                is SyncExpectation.Absent -> current == null
                is SyncExpectation.Match -> current != null && current.version == expect.version
            }
            if (!accepted) {
                throw SyncException(SyncFailure.RemoteChanged, "the precondition failed")
            }
            objects[obj] = SyncFileRead(data.copyOf(), "v${++nextVersion}")
        }

        override suspend fun makeDirectories() = Unit
    }
}
