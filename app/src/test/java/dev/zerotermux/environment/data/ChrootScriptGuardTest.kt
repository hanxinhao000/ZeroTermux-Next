package dev.zerotermux.environment.data

import dev.zerotermux.environment.Distribution
import dev.zerotermux.environment.EnvironmentStatus
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.RuntimeKind
import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Plugin script sessions on chroot environments: ruri mounts live in the shared
 * mount-master namespace and only the environment's own lifecycle tears them
 * down, so a script process launched while the environment cannot own them
 * must be refused before it ever runs.
 */
class ChrootScriptGuardTest {

    @get:Rule
    val folder = TemporaryFolder()

    private fun env(status: EnvironmentStatus, runtime: RuntimeKind = RuntimeKind.Chroot) =
        LinuxEnvironment(
            id = 7,
            distribution = Distribution.Debian,
            runtime = runtime,
            storage = "1 GB",
            status = status,
        )

    /** An environment directory whose one-time ownership restore has landed. */
    private fun restoredDir(): File =
        folder.newFolder().apply { File(this, ChrootOwnership.RESTORED_NAME).writeText("") }

    @Test
    fun `running chroot environment with restore done hosts script sessions`() {
        val envDir = restoredDir()
        assertTrue(
            pluginScriptSessionAllowed(envDir, env(EnvironmentStatus.Running), viaSessionRecord = false),
        )
        assertTrue(
            pluginScriptSessionAllowed(envDir, env(EnvironmentStatus.Running), viaSessionRecord = true),
        )
    }

    @Test
    fun `chroot environment that is not running refuses detached script sessions`() {
        // Info rows, panels, background tasks and service.stop all launch detached
        // ruri sessions; on an env that is not running their mounts would have no
        // teardown owner — the leak the census recorded as 444 mounts per detail
        // page open.
        val envDir = restoredDir()
        for (status in listOf(
            EnvironmentStatus.Stopped,
            EnvironmentStatus.Failed,
            EnvironmentStatus.Starting,
        )) {
            assertFalse(
                "$status",
                pluginScriptSessionAllowed(envDir, env(status), viaSessionRecord = false),
            )
        }
    }

    @Test
    fun `ready chroot environment only hosts session-record scripts`() {
        // run:"session" registers a terminal session right after its spec is
        // built, so a Ready environment goes live and owns the mounts like a
        // terminal does; a detached call would leave them behind.
        val envDir = restoredDir()
        assertFalse(
            pluginScriptSessionAllowed(envDir, env(EnvironmentStatus.Ready), viaSessionRecord = false),
        )
        assertTrue(
            pluginScriptSessionAllowed(envDir, env(EnvironmentStatus.Ready), viaSessionRecord = true),
        )
    }

    @Test
    fun `session-record scripts still refuse chroot environments that are not running`() {
        val envDir = restoredDir()
        for (status in listOf(
            EnvironmentStatus.Stopped,
            EnvironmentStatus.Failed,
            EnvironmentStatus.Starting,
        )) {
            assertFalse(
                "$status",
                pluginScriptSessionAllowed(envDir, env(status), viaSessionRecord = true),
            )
        }
    }

    @Test
    fun `running chroot environment still refuses while the ownership restore is pending`() {
        // newSession applies the same rule to terminal records: until the marker
        // lands the rootfs owners are wrong and no process may run inside it.
        val envDir = folder.newFolder()
        assertFalse(
            pluginScriptSessionAllowed(envDir, env(EnvironmentStatus.Running), viaSessionRecord = false),
        )
        assertFalse(
            pluginScriptSessionAllowed(envDir, env(EnvironmentStatus.Running), viaSessionRecord = true),
        )
        // A missing environment directory cannot hold the marker either.
        assertFalse(
            pluginScriptSessionAllowed(
                File(envDir, "missing"), env(EnvironmentStatus.Running), viaSessionRecord = false,
            ),
        )
    }

    @Test
    fun `exporting chroot environment refuses script sessions`() {
        // While the backup export packs the rootfs, a script session's ruri
        // mounts would land inside tar's walk and leak into the package; the
        // gate refuses every launch path until the export ends.
        val envDir = restoredDir()
        val running = env(EnvironmentStatus.Running)
        ChrootExportGate.begin(running.id)
        try {
            assertFalse(
                pluginScriptSessionAllowed(envDir, running, viaSessionRecord = false),
            )
            assertFalse(
                pluginScriptSessionAllowed(envDir, running, viaSessionRecord = true),
            )
        } finally {
            ChrootExportGate.end(running.id)
        }
        assertTrue(pluginScriptSessionAllowed(envDir, running, viaSessionRecord = false))
        // The gate names environment ids, not runtimes: an id it never saw
        // keeps hosting scripts exactly as before.
        ChrootExportGate.begin(999L)
        try {
            assertTrue(pluginScriptSessionAllowed(envDir, running, viaSessionRecord = false))
        } finally {
            ChrootExportGate.end(999L)
        }
    }

    @Test
    fun `other runtimes host scripts on environments that are not running`() {
        // Only ruri leaves mounts behind; proot and chroot-ng sessions die with
        // their process, so stopped environments keep hosting scripts there.
        val envDir = folder.newFolder()
        for (runtime in listOf(
            RuntimeKind.PRoot,
            RuntimeKind.ChrootNg,
            RuntimeKind.Termux,
            RuntimeKind.Plugin,
        )) {
            assertTrue(
                "$runtime",
                pluginScriptSessionAllowed(
                    envDir, env(EnvironmentStatus.Stopped, runtime), viaSessionRecord = false,
                ),
            )
            assertTrue(
                "$runtime",
                pluginScriptSessionAllowed(
                    envDir, env(EnvironmentStatus.Failed, runtime), viaSessionRecord = true,
                ),
            )
        }
    }
}
