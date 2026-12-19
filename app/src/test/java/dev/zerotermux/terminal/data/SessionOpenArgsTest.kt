package dev.zerotermux.terminal.data

import dev.zerotermux.environment.Distribution
import dev.zerotermux.environment.EnvironmentStatus
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.OsReleaseInfo
import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.environment.SessionStart
import dev.zerotermux.plugins.data.RegionImplementationException
import dev.zerotermux.plugins.region.RegionContracts
import dev.zerotermux.plugins.region.argsProblems
import dev.zerotermux.plugins.region.resultProblems
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** The `session.open@1` arguments the host builds and the starts it reads back. */
class SessionOpenArgsTest {

    private val environment = LinuxEnvironment(
        id = 7,
        distribution = Distribution.Debian,
        runtime = RuntimeKind.PRoot,
        status = EnvironmentStatus.Running,
        osRelease = OsReleaseInfo(id = "debian", idLike = listOf("linux"), versionId = "13"),
    )
    private val defaults = SessionStart(listOf("/bin/bash", "-l"), null, mapOf("HOME" to "/root", "SHELL" to "/bin/bash"))
    private val contract = RegionContracts.SessionOpen

    private fun encoded() = SessionOpenArgs.encode(environment, null, defaults, "build")

    @Test
    fun `the arguments keep the contract`() {
        val args = encoded()
        assertTrue(contract.argsProblems(args, args).isEmpty())
        assertEquals(JSONArray(listOf("/bin/bash", "-l")).toString(), args.getJSONArray("command").toString())
        assertTrue(args.isNull("workingDirectory"))
        assertEquals("proot", args.getJSONObject("environment").getString("runtime"))
        assertEquals(true, args.getJSONObject("environment").getBoolean("root"))
        assertEquals("build", SessionOpenArgs.title(args))
    }

    @Test
    fun `an untouched start reads back as the defaults`() {
        assertEquals(defaults, SessionOpenArgs.start(encoded(), defaults))
    }

    @Test
    fun `a changed start reads back and a start the host cannot launch fails the open`() {
        val changed = encoded().put("workingDirectory", "/srv").put("variables", JSONObject().put("A", "b")).put("title", JSONObject.NULL)
        assertEquals(SessionStart(listOf("/bin/bash", "-l"), "/srv", mapOf("A" to "b")), SessionOpenArgs.start(changed, defaults))
        assertNull(SessionOpenArgs.title(changed))
        assertThrows(RegionImplementationException::class.java) {
            SessionOpenArgs.start(encoded().put("workingDirectory", "srv"), defaults)
        }
        assertThrows(RegionImplementationException::class.java) {
            SessionOpenArgs.start(encoded().put("command", JSONArray()), defaults)
        }
    }

    @Test
    fun `a replacement supplies the command and the host keeps the rest`() {
        val value = JSONObject().put("command", JSONArray(listOf("/usr/bin/tmux", "attach")))
        // What a replacer answers keeps the result contract without the session the host fills in.
        assertTrue(contract.resultProblems(null, value).isEmpty())
        val start = SessionOpenArgs.replacement(value, encoded(), defaults)
        assertEquals(listOf("/usr/bin/tmux", "attach"), start.command)
        assertEquals(defaults.variables, start.variables)
        assertThrows(RegionImplementationException::class.java) {
            SessionOpenArgs.replacement(JSONObject(), encoded(), defaults)
        }
    }
}
