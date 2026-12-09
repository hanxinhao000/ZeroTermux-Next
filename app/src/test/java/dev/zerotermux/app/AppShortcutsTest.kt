package dev.zerotermux.app

import dev.zerotermux.environment.Distribution
import dev.zerotermux.environment.EnvironmentActivity
import dev.zerotermux.environment.EnvironmentSnapshot
import dev.zerotermux.environment.EnvironmentStatus
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.environment.TerminalSession
import dev.zerotermux.ssh.SshHost
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AppShortcutsTest {
    private fun env(id: Long, name: String? = null) = LinuxEnvironment(
        id = id,
        distribution = Distribution.Debian,
        runtime = RuntimeKind.PRoot,
        storage = "1 GB",
        status = EnvironmentStatus.Running,
        customName = name,
    )

    private fun session(envId: Long, at: Long) = TerminalSession(
        id = envId * 10,
        environmentId = envId,
        number = 1,
        directory = "~",
        lastCommand = null,
        lastActiveAt = at,
    )

    private fun host(id: String, name: String, connectedAt: Long?) = SshHost(
        id = id,
        name = name,
        address = "$id.example",
        username = "u",
        port = 22,
        lastConnectedAt = connectedAt,
    )

    @Test
    fun `live readings churn does not change the shortcut content`() {
        val base = EnvironmentSnapshot(
            environments = listOf(
                env(4).copy(activity = EnvironmentActivity(1, 2, 3f, List(40) { 0.1f })),
            ),
            terminals = listOf(session(4, 100)),
        )
        // The 2 s activity sampler keeps updating these fields without anything the
        // shortcut actually shows having changed — publishAppShortcuts must not run.
        val churned = base.copy(
            environments = base.environments.map {
                it.copy(
                    activity = EnvironmentActivity(9, 9, 99f, List(40) { 0.9f }),
                    storage = "2 GB",
                    startedAt = 555,
                )
            },
            terminals = base.terminals.map { it.copy(lastActiveAt = 999) },
        )
        assertEquals(appShortcutContent(base, emptyList()), appShortcutContent(churned, emptyList()))
    }

    @Test
    fun `a different latest terminal changes the content`() {
        val snapshot = EnvironmentSnapshot(
            environments = listOf(env(4), env(5, "work")),
            terminals = listOf(session(4, 100), session(5, 200)),
        )
        val content = appShortcutContent(snapshot, emptyList())
        assertEquals(5L, content.environmentId)
        assertEquals("work", content.environmentCustomName)
    }

    @Test
    fun `no terminals means no environment shortcut`() {
        val content = appShortcutContent(EnvironmentSnapshot(environments = listOf(env(4))), emptyList())
        assertNull(content.environmentId)
    }

    @Test
    fun `host choice changes the content but connect timestamps do not`() {
        val a = host("a", "alpha", 100)
        val b = host("b", "beta", 200)
        val snapshot = EnvironmentSnapshot(environments = emptyList(), terminals = emptyList())
        // The shortcut names the most recently connected host; reordering the same list
        // changes nothing.
        assertEquals(
            appShortcutContent(snapshot, listOf(a, b)),
            appShortcutContent(snapshot, listOf(b, a)),
        )
        // A different last-connected host — or none at all — is different content.
        assertNotEquals(
            appShortcutContent(snapshot, listOf(a)),
            appShortcutContent(snapshot, listOf(a, b)),
        )
        // The timestamp itself is not part of the content: fresher readings of the same
        // hosts must not republish the shortcuts.
        assertEquals(
            appShortcutContent(snapshot, listOf(a, b)),
            appShortcutContent(
                snapshot,
                listOf(a.copy(lastConnectedAt = 1), b.copy(lastConnectedAt = 999)),
            ),
        )
    }
}
