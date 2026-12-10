package dev.zerotermux.ai.data

import dev.zerotermux.ai.AgentReply
import dev.zerotermux.ai.AgentStep
import dev.zerotermux.ai.AgentText
import dev.zerotermux.ai.AgentTurn
import dev.zerotermux.environment.PackageManager
import dev.zerotermux.environment.Distribution
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The scripted package commands follow the environment's distribution through the shared
 * [PackageManager] table; an unknown system keeps the apt fallback.
 */
class MockAiAgentTest {

    private fun history(size: Int) = (1..size).map {
        AgentTurn(AgentStep("true", AgentText.Literal("ok")), ran = true, output = emptyList())
    }

    /** The install step's command: two earlier steps (check, refresh) must have happened. */
    private suspend fun installCommand(distribution: Distribution?): String {
        val reply = MockAiAgent.next("安装 git", history(2), distribution)
        return (reply as AgentReply.Run).step.command
    }

    @Test
    fun packageManagerTableCoversEveryBucket() {
        assertEquals(PackageManager.Apt, PackageManager.of(Distribution.Debian))
        assertEquals(PackageManager.Apt, PackageManager.of(Distribution.Ubuntu))
        assertEquals(PackageManager.Apt, PackageManager.of(Distribution.Kali))
        assertEquals(PackageManager.Apk, PackageManager.of(Distribution.Alpine))
        assertEquals(PackageManager.Pkg, PackageManager.of(Distribution.Termux))
        assertEquals(PackageManager.Pacman, PackageManager.of(Distribution.Arch))
        assertEquals(PackageManager.Dnf, PackageManager.of(Distribution.Fedora))
        assertEquals(PackageManager.Dnf, PackageManager.of(Distribution.Rocky))
        assertEquals(PackageManager.Dnf, PackageManager.of(Distribution.OpenEuler))
        assertEquals(PackageManager.Zypper, PackageManager.of(Distribution.OpenSuse))
        assertEquals(PackageManager.XbpsInstall, PackageManager.of(Distribution.Void))
        assertNull(PackageManager.of(Distribution.Other))
        assertNull(PackageManager.of(null))
    }

    @Test
    fun installOnArchUsesPacman() = runBlocking {
        assertTrue(installCommand(Distribution.Arch).contains("pacman"))
    }

    @Test
    fun installOnFedoraUsesDnf() = runBlocking {
        assertTrue(installCommand(Distribution.Fedora).contains("dnf"))
    }

    @Test
    fun installOnOpenSuseUsesZypper() = runBlocking {
        assertTrue(installCommand(Distribution.OpenSuse).contains("zypper"))
    }

    @Test
    fun installOnVoidUsesXbps() = runBlocking {
        assertTrue(installCommand(Distribution.Void).contains("xbps-install"))
    }

    @Test
    fun installOnKaliUsesApt() = runBlocking {
        assertTrue(installCommand(Distribution.Kali).contains("apt"))
    }

    @Test
    fun installOnAnUnknownSystemFallsBackToApt() = runBlocking {
        assertTrue(installCommand(null).contains("apt"))
        assertTrue(installCommand(Distribution.Other).contains("apt"))
    }
}
