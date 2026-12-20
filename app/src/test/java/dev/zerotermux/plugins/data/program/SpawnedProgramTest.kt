package dev.zerotermux.plugins.data.program

import dev.zerotermux.plugins.ProgramKey
import dev.zerotermux.plugins.data.PluginScriptRunner
import dev.zerotermux.runtime.LaunchSpec
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test

class SpawnedProgramTest {

    private fun idleProgram(scope: CoroutineScope): SpawnedProgram {
        val spec = LaunchSpec(
            executable = "/bin/sh",
            arguments = listOf("-c", "sleep 30"),
            environment = emptyMap(),
            workingDirectory = System.getProperty("java.io.tmpdir"),
        )
        val process = ProcessBuilder(listOf(spec.executable) + spec.arguments).directory(File(spec.workingDirectory)).start()
        val program = SpawnedProgram(PluginScriptRunner.Spawned(process, null, spec), scope, ledger = null, key = ProgramKey("p", 1))
        program.start({ _, _, _ -> }, { })
        return program
    }

    @Test
    fun `living programs never take the scope's threads from everything else`() = runBlocking {
        assumeTrue("/bin/sh is required", File("/bin/sh").canExecute())
        // One thread: a program that waited for its exit on it would starve the next coroutine.
        val scope = CoroutineScope(Dispatchers.Default.limitedParallelism(1))
        val programs = List(4) { idleProgram(scope) }
        try {
            val answer = withTimeout(5_000) { scope.async { 42 }.await() }
            assertEquals(42, answer)
        } finally {
            programs.forEach { it.terminate() }
        }
    }
}
