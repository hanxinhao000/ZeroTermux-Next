package dev.zerotermux.environment.data

import android.content.SharedPreferences
import dev.zerotermux.download.DownloadResult
import dev.zerotermux.environment.Distribution
import dev.zerotermux.environment.RuntimeKind
import java.io.File
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The mock backend's delete contract, exercised against real files: a delete removes the
 * environment's directory and its record together, never follows a symlink out of the tree,
 * and reports failure — keeping the record — when files could not be removed.
 */
class MockEnvironmentBackendTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private lateinit var filesDir: File
    private lateinit var backend: MockEnvironmentBackend

    @Before
    fun setUp() {
        filesDir = temporaryFolder.newFolder("files")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        backend = MockEnvironmentBackend(
            preferences = FakePreferences(),
            termux = TermuxInstaller(
                filesDir = filesDir,
                scope = scope,
                release = { null },
                bundledArchive = { _, _ -> false },
                secondStage = { false },
            ),
            rootfsInstaller = RootfsInstaller(
                filesDir = filesDir,
                scope = scope,
                networkState = null,
                fetch = { _, _, _ -> DownloadResult.IoError("unused") },
                unpack = { _, staging, _, _, _, _ ->
                    staging.mkdirs()
                    RootfsUnpack.Result.Success(files = 0)
                },
                setup = { _, _ -> },
                startService = {},
            ),
            filesDir = filesDir,
            scope = scope,
        )
    }

    private fun createEnvironment(): Long =
        backend.createEnvironment(Distribution.Debian, "test", RuntimeKind.PRoot, null, null, null)

    private fun envDir(id: Long) = File(filesDir, "environments/$id")

    @Test
    fun deleteAllRemovesFilesAndRecord() = runBlocking {
        val id = createEnvironment()
        val dir = envDir(id)
        File(dir, "rootfs/usr/bin").mkdirs()
        File(dir, "rootfs/usr/bin/tool").writeText("x")
        File(dir, "home").mkdirs()

        assertTrue(backend.deleteAll(setOf(id)))
        assertFalse(dir.exists())
        assertTrue(backend.snapshot.value.environments.none { it.id == id })
    }

    @Test
    fun deleteAllNeverFollowsSymlinksOutOfTheTree() = runBlocking {
        assumeTrue(
            "symlinks need a POSIX filesystem",
            FileSystems.getDefault().supportedFileAttributeViews().contains("posix"),
        )
        val id = createEnvironment()
        val dir = envDir(id)
        dir.mkdirs()
        File(dir, "file.txt").writeText("mine")
        val outside = File(filesDir, "outside").apply { mkdirs() }
        val sentinel = File(outside, "keep.txt").apply { writeText("not ours") }
        Files.createSymbolicLink(File(dir, "escape").toPath(), outside.toPath())

        assertTrue(backend.deleteAll(setOf(id)))
        assertFalse(dir.exists())
        assertTrue("the link's target must survive the delete", sentinel.isFile)
    }

    @Test
    fun deleteAllReportsFailureAndKeepsTheRecord() = runBlocking {
        assumeTrue(
            "POSIX file attributes are required",
            FileSystems.getDefault().supportedFileAttributeViews().contains("posix"),
        )
        val id = createEnvironment()
        val dir = envDir(id)
        dir.mkdirs()
        // The tree delete restores owner bits inside, so the honest block is the parent:
        // without its write bit the environment directory itself cannot be unlinked.
        val parent = dir.parentFile!!
        Files.setPosixFilePermissions(parent.toPath(), PosixFilePermissions.fromString("r-xr-xr-x"))
        try {
            assertFalse(backend.deleteAll(setOf(id)))
            // The record stays so the environment is still listed and the delete can retry.
            assertTrue(backend.snapshot.value.environments.any { it.id == id })
            assertTrue(dir.isDirectory)
        } finally {
            Files.setPosixFilePermissions(
                parent.toPath(), PosixFilePermissions.fromString("rwxr-xr-x"),
            )
        }
    }

    /** In-memory [SharedPreferences]; the backend persists user-created records through it. */
    private class FakePreferences : SharedPreferences {
        private val values = mutableMapOf<String, Any>()

        override fun getAll(): MutableMap<String, *> = values
        override fun getString(key: String, defValue: String?): String? =
            values[key] as? String ?: defValue
        override fun getStringSet(key: String, defValues: MutableSet<String>?): MutableSet<String>? = defValues
        override fun getInt(key: String, defValue: Int): Int = values[key] as? Int ?: defValue
        override fun getLong(key: String, defValue: Long): Long = values[key] as? Long ?: defValue
        override fun getFloat(key: String, defValue: Float): Float = values[key] as? Float ?: defValue
        override fun getBoolean(key: String, defValue: Boolean): Boolean = values[key] as? Boolean ?: defValue
        override fun contains(key: String): Boolean = key in values
        override fun edit(): SharedPreferences.Editor = Editor()
        override fun registerOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener,
        ) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener,
        ) = Unit

        private inner class Editor : SharedPreferences.Editor {
            private val pending = mutableMapOf<String, Any?>()
            private var clearAll = false

            override fun putString(key: String, value: String?): SharedPreferences.Editor =
                apply { pending[key] = value }
            override fun putStringSet(key: String, values: MutableSet<String>?): SharedPreferences.Editor =
                apply { pending[key] = values }
            override fun putInt(key: String, value: Int): SharedPreferences.Editor =
                apply { pending[key] = value }
            override fun putLong(key: String, value: Long): SharedPreferences.Editor =
                apply { pending[key] = value }
            override fun putFloat(key: String, value: Float): SharedPreferences.Editor =
                apply { pending[key] = value }
            override fun putBoolean(key: String, value: Boolean): SharedPreferences.Editor =
                apply { pending[key] = value }
            override fun remove(key: String): SharedPreferences.Editor = apply { pending[key] = null }
            override fun clear(): SharedPreferences.Editor = apply { clearAll = true }
            override fun commit(): Boolean {
                apply()
                return true
            }
            override fun apply() {
                if (clearAll) values.clear()
                pending.forEach { (key, value) ->
                    if (value == null) values.remove(key) else values[key] = value
                }
            }
        }
    }
}
