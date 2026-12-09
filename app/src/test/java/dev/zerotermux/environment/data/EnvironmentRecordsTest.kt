package dev.zerotermux.environment.data

import dev.zerotermux.environment.Distribution
import dev.zerotermux.environment.EnvironmentRecordsFailure
import dev.zerotermux.environment.EnvironmentStatus
import dev.zerotermux.environment.FIRST_USER_ENVIRONMENT_ID
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.PluginRuntimeRef
import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.environment.RootfsSource
import java.io.File
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class EnvironmentRecordsTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    /** The readable half of [decodeEnvironmentRecords]; unreadable input fails the cast loudly. */
    private fun decode(saved: String?, created: String = ""): List<LinuxEnvironment> =
        (decodeEnvironmentRecords(saved, created) as EnvironmentRecords.Loaded).environments

    @Test
    fun `legacy created list becomes user records`() {
        val envs = decode(saved = null, created = "Debian,Ubuntu")
        assertEquals(2, envs.size)
        assertEquals(FIRST_USER_ENVIRONMENT_ID, envs[0].id)
        assertEquals(Distribution.Debian, envs[0].distribution)
        assertEquals(Distribution.Ubuntu, envs[1].distribution)
        assertTrue(envs.all { it.runtime == RuntimeKind.PRoot && it.status.name == "Stopped" })
    }

    @Test
    fun `records round trip keeps identity name runtime profile and rootfs`() {
        val source = RootfsSource(
            itemId = "debian-13",
            url = "debian/dists/trixie/main/binary/arm64/",
            sha256 = "ab12",
            size = 100,
            chunkSize = 50,
            chunkSha256 = listOf("cd34"),
            format = "tar.zst",
            compression = "zstd",
            distribution = "debian",
            release = "trixie",
            installedSize = 300,
        )
        val env = LinuxEnvironment(
            id = 7,
            distribution = Distribution.Alpine,
            runtime = RuntimeKind.ChrootNg,
            storage = "1 GB",
            status = dev.zerotermux.environment.EnvironmentStatus.Stopped,
            customName = "build box",
            declaredRuntimes = setOf(RuntimeKind.PRoot, RuntimeKind.ChrootNg),
            profileId = "default-ChrootNg",
            rootfs = source,
        )
        val decoded = decode(encodeEnvironmentRecords(listOf(env)))
        assertEquals(1, decoded.size)
        val back = decoded.single()
        assertEquals(7L, back.id)
        assertEquals(Distribution.Alpine, back.distribution)
        assertEquals("build box", back.customName)
        assertEquals(RuntimeKind.ChrootNg, back.runtime)
        assertEquals(setOf(RuntimeKind.PRoot, RuntimeKind.ChrootNg), back.declaredRuntimes)
        assertEquals("default-ChrootNg", back.profileId)
        assertEquals(source, back.rootfs)
    }

    @Test
    fun `last used time survives the record round trip`() {
        val used = newEnvironmentRecord(7, Distribution.Alpine).copy(lastUsedAt = 1_700_000_000_000L)
        val fresh = newEnvironmentRecord(8, Distribution.Debian)
        val decoded = decode(encodeEnvironmentRecords(listOf(used, fresh)))
        assertEquals(1_700_000_000_000L, decoded.single { it.id == 7L }.lastUsedAt)
        assertNull(decoded.single { it.id == 8L }.lastUsedAt)
    }

    @Test
    fun `local import rootfs survives the record round trip without a hash`() {
        // Backup imports point at a file already on the device, so they store no sha256;
        // dropping the source on decode would hide the install state and break install().
        val source = RootfsSource(
            itemId = "backup",
            url = "file:///sdcard/Download/env-backup.tar",
            sha256 = "",
            size = 3_160_228,
            chunkSize = null,
            chunkSha256 = emptyList(),
            format = "zerotermux-backup",
            compression = "xz",
            distribution = "alpine",
            release = "3.22",
            installedSize = 9_000_000,
            entryPrefix = "data/data/com.termux/files/home/Alpine",
        )
        val env = newEnvironmentRecord(7, Distribution.Alpine).copy(rootfs = source)
        assertEquals(source, decode(encodeEnvironmentRecords(listOf(env))).single().rootfs)
    }

    @Test
    fun `remote rootfs without a hash is not a valid record`() {
        val env = newEnvironmentRecord(7, Distribution.Alpine).copy(
            rootfs = RootfsSource(
                itemId = "debian-13",
                url = "debian/dists/trixie/main/binary/arm64/rootfs.tar.zst",
                sha256 = "",
                size = 100,
                chunkSize = null,
                chunkSha256 = emptyList(),
                format = "rootfs-tar",
                compression = "zstd",
                distribution = "debian",
                release = "trixie",
                installedSize = 300,
            ),
        )
        assertNull(decode(encodeEnvironmentRecords(listOf(env))).single().rootfs)
    }

    @Test
    fun `plugin runtime records round trip with their ref`() {
        val env = newEnvironmentRecord(9, Distribution.Ubuntu).copy(
            runtime = RuntimeKind.Plugin,
            pluginRuntime = PluginRuntimeRef(pluginId = "dev.example.vm", runtimeId = "main"),
        )
        val back = decode(encodeEnvironmentRecords(listOf(env))).single()
        assertEquals(RuntimeKind.Plugin, back.runtime)
        assertEquals(PluginRuntimeRef("dev.example.vm", "main"), back.pluginRuntime)
    }

    @Test
    fun `plugin runtime name alone forces the plugin runtime on decode`() {
        // A record written by a build that stored only the kind still reads as Plugin;
        // its missing ref makes it unavailable rather than a builtin runtime.
        val json = """[{"id":6,"distribution":"Debian","name":"","runtime":"Plugin",
            "declaredRuntimes":null,"profileId":null,"rootfs":null,"pluginRuntime":null}]"""
        val env = decode(saved = json).single()
        assertEquals(RuntimeKind.Plugin, env.runtime)
        assertNull(env.pluginRuntime)
    }

    @Test
    fun `builtin ids and non rootfs runtimes never persist`() {
        val termux = LinuxEnvironment(
            id = 3, distribution = Distribution.Termux, runtime = RuntimeKind.Termux,
            storage = "0 MB", status = dev.zerotermux.environment.EnvironmentStatus.Ready,
        )
        val user = newEnvironmentRecord(4, Distribution.Debian).copy(runtime = RuntimeKind.Avf)
        val json = encodeEnvironmentRecords(listOf(termux, user))
        val array = JSONArray(json)
        assertEquals(1, array.length())
        assertEquals(4, array.getJSONObject(0).getLong("id"))
        // Avf is not a rootfs runtime, so the record falls back to PRoot on decode.
        assertEquals(RuntimeKind.PRoot, decode(json).single().runtime)
    }

    @Test
    fun `broken records are skipped not fatal`() {
        val json = """[{"id":4,"distribution":"Debian"},{"id":2,"distribution":"Ubuntu"},"junk",{"id":9}]"""
        val envs = decode(json)
        assertEquals(1, envs.size)
        assertEquals(4L, envs.single().id)
        assertNull(envs.single().rootfs)
    }

    @Test
    fun `unparseable saved value is unreadable not an empty list`() {
        // The old code returned emptyList() here, so the next save wrote "[]" over the data.
        assertEquals(EnvironmentRecords.Unreadable, decodeEnvironmentRecords("not json", ""))
        assertEquals(EnvironmentRecords.Unreadable, decodeEnvironmentRecords("{\"a\":1}", ""))
        // An empty array is a readable "no environments", not a failure.
        assertEquals(
            emptyList<LinuxEnvironment>(),
            (decodeEnvironmentRecords("[]", "") as EnvironmentRecords.Loaded).environments,
        )
    }

    @Test
    fun `unreadable records refuse to be overwritten`() {
        val prefs = FakePreferences(mapOf("environments" to "corrupt{"))
        persistEnvironmentRecords(
            prefs, emptyList(), FIRST_USER_ENVIRONMENT_ID, EnvironmentRecordsFailure.Unreadable,
        )
        assertEquals("corrupt{", prefs.getString("environments", null))
        // Without the failure the same call writes normally.
        persistEnvironmentRecords(prefs, emptyList(), FIRST_USER_ENVIRONMENT_ID, null)
        assertEquals("[]", prefs.getString("environments", null))
    }

    @Test
    fun `example profile ids never come back from disk`() {
        // An environment edited while examples were on can carry an example- profile id; once
        // examples are off that reference is dead, so the record must not keep it.
        val json = """
            [{"id":5,"distribution":"Debian","name":"","runtime":"PRoot",
              "declaredRuntimes":null,"profileId":"example-development","rootfs":null}]
        """.trimIndent()
        val envs = decode(saved = json)
        assertEquals(1, envs.size)
        assertNull(envs.single().profileId)
    }

    // -- the legacy Termux environment --------------------------------------------

    @Test
    fun `the legacy termux flag becomes a record and its files move under its id`() {
        val filesDir = temporaryFolder.newFolder("files")
        // The old layout kept everything at the files root.
        File(filesDir, "usr/bin").mkdirs()
        File(filesDir, "home").mkdirs()
        File(filesDir, "tcache").mkdirs()
        File(filesDir, "termux").mkdirs()
        File(filesDir, "termux/second-stage.done").writeText("v9")
        val prefs = FakePreferences(mapOf("termux_enabled" to true))

        migrateTermuxEnvironment(prefs, filesDir)

        val envs = decode(saved = prefs.getString("environments", null))
        assertEquals(1, envs.size)
        val env = envs.single()
        assertEquals(FIRST_USER_ENVIRONMENT_ID, env.id)
        assertEquals(Distribution.Termux, env.distribution)
        assertEquals(RuntimeKind.Termux, env.runtime)
        assertFalse(prefs.getBoolean("termux_enabled", false))
        assertEquals(FIRST_USER_ENVIRONMENT_ID + 1, prefs.getLong("next_environment_id", 0))
        // The files moved under environments/<id>/; the files root is clean.
        val envDir = File(filesDir, "environments/${env.id}")
        assertTrue(File(envDir, "usr/bin").isDirectory)
        assertTrue(File(envDir, "home").isDirectory)
        assertTrue(File(envDir, "tcache").isDirectory)
        assertEquals("v9", File(envDir, "termux/second-stage.done").readText())
        assertFalse(File(filesDir, "usr").exists())
        assertFalse(File(filesDir, "termux").exists())
    }

    @Test
    fun `an existing Termux record absorbs the flag without duplicating`() {
        // A record already on disk (a newer build wrote it) means the flag only marks
        // "this install predates records": its files still move, under the earliest id.
        val filesDir = temporaryFolder.newFolder("files")
        File(filesDir, "usr").mkdirs()
        File(filesDir, "home").mkdirs()
        val existing = encodeEnvironmentRecords(
            listOf(
                newEnvironmentRecord(6, Distribution.Termux).copy(
                    runtime = RuntimeKind.Termux, customName = "old",
                ),
                newEnvironmentRecord(7, Distribution.Termux).copy(
                    runtime = RuntimeKind.Termux, customName = "new",
                ),
            ),
        )
        val prefs = FakePreferences(
            mapOf("environments" to existing, "termux_enabled" to true),
        )

        migrateTermuxEnvironment(prefs, filesDir)

        val envs = decode(saved = prefs.getString("environments", null))
        assertEquals(listOf(6L, 7L), envs.map { it.id })
        // Only the earliest Termux record gets the files-root move.
        assertTrue(File(filesDir, "environments/6/usr").isDirectory)
        assertTrue(File(filesDir, "environments/6/home").isDirectory)
        assertFalse(File(filesDir, "environments/7").exists())
        assertFalse(File(filesDir, "usr").exists())
        assertFalse(prefs.getBoolean("termux_enabled", false))
    }

    @Test
    fun `a flag with no installable record writes nothing when records are unreadable`() {
        val filesDir = temporaryFolder.newFolder("files")
        val prefs = FakePreferences(
            mapOf("environments" to "corrupt{", "termux_enabled" to true),
        )

        migrateTermuxEnvironment(prefs, filesDir)

        // The unreadable store keeps both the value and the flag for the next launch.
        assertEquals("corrupt{", prefs.getString("environments", null))
        assertTrue(prefs.getBoolean("termux_enabled", true))
    }

    @Test
    fun `uniqueTermuxName numbers duplicates like the creation screen`() {
        fun env(id: Long, name: String?, distribution: Distribution = Distribution.Termux) =
            LinuxEnvironment(
                id, distribution, RuntimeKind.Termux, "0 MB", EnvironmentStatus.Stopped,
                customName = name,
            )

        assertEquals("Termux", uniqueTermuxName(emptyList(), "Termux"))
        // A Termux record without a custom name already shows the base label: taken.
        assertEquals("Termux (2)", uniqueTermuxName(listOf(env(4, null)), "Termux"))
        assertEquals(
            "Termux (3)",
            uniqueTermuxName(listOf(env(4, null), env(5, "Termux (2)")), "Termux"),
        )
        // Every custom name counts, whichever environment carries it.
        assertEquals(
            "Termux (2)",
            uniqueTermuxName(listOf(env(4, "Termux", Distribution.Debian)), "Termux"),
        )
        // The base itself is still free when only numbered duplicates are taken.
        assertEquals(
            "Termux",
            uniqueTermuxName(listOf(env(4, "Termux (2)")), "Termux"),
        )
    }
}
