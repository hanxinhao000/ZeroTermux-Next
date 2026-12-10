package dev.zerotermux.terminal.data

import dev.zerotermux.environment.Distribution
import dev.zerotermux.environment.EnvironmentStatus
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.environment.TerminalSession
import dev.zerotermux.environment.data.environmentRootfsDir
import dev.zerotermux.environment.data.rootfsReadyMarker
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Which session ids keep a live pty process: a session survives only while its environment's
 * files are really on the device, and the dormant ids the inactive backend still holds are
 * kept unconditionally so a mock-data switch cannot reap them.
 */
class RealSessionIdsTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private lateinit var filesDir: File

    @Before
    fun setUp() {
        filesDir = temporaryFolder.newFolder("files")
    }

    private fun environment(id: Long, runtime: RuntimeKind = RuntimeKind.Termux) = LinuxEnvironment(
        id = id,
        distribution = if (runtime == RuntimeKind.Termux) Distribution.Termux else Distribution.Debian,
        runtime = runtime,
        storage = "1 GB",
        status = EnvironmentStatus.Stopped,
    )

    private fun session(id: Long, environmentId: Long) = TerminalSession(
        id = id,
        environmentId = environmentId,
        number = id.toInt(),
        directory = "/",
        lastCommand = null,
        lastActiveAt = 0,
    )

    private fun installTermux(environment: LinuxEnvironment) {
        File(filesDir, "environments/${environment.id}/usr").mkdirs()
    }

    private fun installRootfs(environment: LinuxEnvironment) {
        val rootfs = environmentRootfsDir(filesDir, environment)
        File(rootfs, "etc").mkdirs()
        File(rootfs, "etc/resolv.conf").writeText("nameserver 8.8.8.8\n")
        File(rootfs, "etc/hosts").writeText("127.0.0.1\tlocalhost\n")
        rootfsReadyMarker(filesDir, environment.id).writeText("")
    }

    @Test
    fun keepsOnlySessionsWhoseEnvironmentFilesAreOnDevice() {
        val termux = environment(1)
        val rootfs = environment(2, RuntimeKind.PRoot)
        val missing = environment(3, RuntimeKind.PRoot)
        val avf = environment(4, RuntimeKind.Avf)
        installTermux(termux)
        installRootfs(rootfs)

        val ids = realSessionIds(
            sessions = listOf(
                session(10, 1), session(11, 2), session(12, 3), session(13, 4),
            ),
            environments = listOf(termux, rootfs, missing, avf),
            filesDir = filesDir,
            keepIds = emptySet(),
        )

        assertEquals(setOf(10L, 11L), ids)
    }

    @Test
    fun dropsSessionsWhoseEnvironmentIsNotListed() {
        val installed = environment(1)
        installTermux(installed)

        val ids = realSessionIds(
            sessions = listOf(session(10, 1), session(20, 99)),
            environments = listOf(installed),
            filesDir = filesDir,
            keepIds = emptySet(),
        )

        assertEquals(setOf(10L), ids)
    }

    @Test
    fun keepIdsSurviveWithoutEnvironmentOrFiles() {
        val installed = environment(1)
        val missing = environment(2, RuntimeKind.PRoot)
        installTermux(installed)

        val ids = realSessionIds(
            sessions = listOf(session(10, 1), session(30, 2)),
            environments = listOf(installed, missing),
            filesDir = filesDir,
            keepIds = setOf(30L, 77L),
        )

        // Session 30's environment has no files and session 77 has no record at all; both are
        // dormant ids the inactive backend still holds, so both keep their processes.
        assertEquals(setOf(10L, 30L, 77L), ids)
    }

    @Test
    fun noSessionsReapsEverythingExceptKeepIds() {
        val ids = realSessionIds(
            sessions = emptyList(),
            environments = emptyList(),
            filesDir = filesDir,
            keepIds = setOf(5L),
        )

        assertEquals(setOf(5L), ids)
    }
}
