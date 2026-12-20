package dev.zerotermux.verify

import dev.zerotermux.plugins.data.PluginScriptRunner
import org.junit.rules.ExternalResource

/**
 * Lets tests that start real child processes signal them: the runner's device call is
 * android.system.Os.kill, which a JVM unit test does not have, so the host's `kill` stands
 * in for the length of the test.
 */
class HostSignals : ExternalResource() {
    private val original = PluginScriptRunner.sendSignal

    override fun before() {
        // "--" keeps a negative id (a process group) from being read as an option.
        PluginScriptRunner.sendSignal = { pid, signal -> runTestProcess(listOf("kill", "-$signal", "--", pid.toString())) }
    }

    override fun after() {
        PluginScriptRunner.sendSignal = original
    }
}
