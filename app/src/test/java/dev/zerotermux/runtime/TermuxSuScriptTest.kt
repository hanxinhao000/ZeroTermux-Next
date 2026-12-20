package dev.zerotermux.runtime

import dev.zerotermux.runtime.data.BUILTIN_SU_PASSTHROUGH_PATHS
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Runs the Termux su launcher asset with the host's sh, the way PRoot starts it for the su of
 * termux-tools: `termux-su.sh SU ENVIRONMENT_DIR PTY [ARGUMENT...]`. The fake su records what
 * the launcher hands it.
 */
class TermuxSuScriptTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val assetDir: File = generateSequence(File("").absoluteFile) { it.parentFile }
        .map { File(it, "src/main/assets/termux-su") }
        .first { it.isDirectory }

    /** termux-tools 1.48.0, scripts/su.in: the su paths it tries, in order. */
    private val termuxToolsLookup = listOf(
        "/debug_ramdisk/su", "/sbin/su", "/system/sbin/su", "/system/bin/su",
        "/system/xbin/su", "/su/bin/su", "/magisk/.core/bin/su",
    )

    private data class Run(val exitCode: Int, val stdout: String, val stderr: String)

    private val envDir = "/data/user/0/dev.zerotermux/files/environments/7"

    /** The launcher, copied to a directory as in the app's files directory. */
    private fun scriptDir(): File = temporaryFolder.newFolder().also { dir ->
        File(dir, "termux-su.sh").writeText(File(assetDir, "termux-su.sh").readText())
    }

    /** Runs the launcher in a cleared environment, [pty] being PRoot's PROOT_SU_PTY or empty. */
    private fun run(
        dir: File,
        su: File,
        args: List<String>,
        env: Map<String, String>,
        pty: String = "",
    ): Run {
        val process = ProcessBuilder(
            listOf("/bin/sh", File(dir, "termux-su.sh").path, su.path, envDir, pty, rootProgram(su).path) + args,
        )
            .directory(temporaryFolder.root)
            .apply {
                environment().clear()
                environment().putAll(env)
            }
            .start()
        process.outputStream.close()
        val stdout = process.inputStream.bufferedReader().readText()
        val stderr = process.errorStream.bufferedReader().readText()
        return Run(process.waitFor(), stdout, stderr)
    }

    /**
     * A fake su that writes its arguments, NUL-separated, and its environment to files, then
     * runs the command string it got for -c, whose program is the recorder, so the test sees
     * the arguments libztroot.so would get. It names programs by absolute path because it runs
     * with termux-tools' PATH, which the host does not have.
     */
    private fun fakeSu(): File {
        val dir = temporaryFolder.newFolder()
        File(dir, "recorder").apply {
            writeText("#!/bin/sh\nprintf '%s\\0' \"\$@\" > '${dir.path}/launcher-args'\n")
            setExecutable(true)
        }
        return File(dir, "su").apply {
            writeText(
                """
                #!/bin/sh
                printf '%s\0' "${'$'}@" > '${dir.path}/su-args'
                /usr/bin/env > '${dir.path}/su-env'
                shift ${'$'}((${'$'}# - 1))
                eval "${'$'}1"
                """.trimIndent() + "\n",
            )
            setExecutable(true)
        }
    }

    /** Stands in for libztroot.so: records the arguments it gets, as the root program would see them. */
    private fun rootProgram(su: File): File = File(su.parentFile, "recorder")

    private fun recorded(su: File, name: String): List<String> =
        File(su.parentFile, name).readText().split('\u0000').dropLast(1)

    private fun recordedEnv(su: File): Map<String, String> =
        File(su.parentFile, "su-env").readLines().filter { "=" in it }
            .associate { it.substringBefore("=") to it.substringAfter("=") }

    /** What termux-tools' su leaves in the environment when it execs the Android su. */
    private val suEnv = mapOf(
        "PATH" to "/debug_ramdisk:/sbin:/sbin/su:/su/bin:/su/xbin:/system/bin:/system/xbin",
        "HOME" to "/data/data/com.termux/files/home",
        "TERM" to "xterm-256color",
    )

    @Test
    fun everyPathTermuxToolsTriesIsPassedThroughPRoot() {
        assertTrue(BUILTIN_SU_PASSTHROUGH_PATHS.containsAll(termuxToolsLookup))
    }

    @Test
    fun itRunsTheSuPRootNamedWithTheCallersArgumentsUnchanged() {
        val dir = scriptDir()
        val su = fakeSu()
        val args = listOf("-c", "printf '%s|' \"it's\" 'a b' '\$HOME'", "", "'", "--", "-i x", "\\n")
        val result = run(dir, su, args, suEnv)
        assertEquals(result.stderr, 0, result.exitCode)
        val suArgs = recorded(su, "su-args")
        assertEquals(listOf("-p", "-c"), suArgs.take(2))
        assertEquals(3, suArgs.size)
        val launcherArgs = recorded(su, "launcher-args")
        assertEquals(listOf("nsexec", envDir), launcherArgs.take(2))
        // The caller's directory, which the host may spell through a symbolic link.
        assertEquals(temporaryFolder.root.canonicalPath, File(launcherArgs[2]).canonicalPath)
        // The PATH termux-tools left for the su, then the su and the caller's arguments.
        assertEquals(suEnv.getValue("PATH"), launcherArgs[3])
        assertEquals(listOf(su.path) + args, launcherArgs.drop(4))
    }

    @Test
    fun withoutArgumentsTheRootShellGetsNone() {
        val dir = scriptDir()
        val su = fakeSu()
        run(dir, su, emptyList(), suEnv)
        assertEquals(listOf(su.path), recorded(su, "launcher-args").drop(4))
    }

    @Test
    fun suKeepsTheEnvironmentTermuxToolsLeftItAndAddsNothing() {
        val dir = scriptDir()
        val su = fakeSu()
        run(dir, su, emptyList(), suEnv)
        val env = recordedEnv(su)
        for ((name, value) in suEnv) assertEquals(name, value, env[name])
        assertFalse(env.keys.any { it.startsWith("ZT_") || it.startsWith("PROOT_") })
    }

    @Test
    fun theSuRunsTheRootProgramPRootNamedAndNothingElse() {
        val su = fakeSu()
        run(scriptDir(), su, emptyList(), suEnv)
        // The recorder is the program the command string runs; it ran, so the string named it.
        assertTrue(File(su.parentFile, "launcher-args").exists())
        assertEquals(1, recorded(su, "su-args").count { it.startsWith("exec ") })
        assertTrue(recorded(su, "su-args").last().startsWith("exec '${rootProgram(su).path}' 'nsexec' "))
    }

    @Test
    fun magiskSuGetsNoPseudoTerminalWhenStdinIsNotATerminal() {
        // stdin here is a pipe; with a terminal, an interactive call would get -i first.
        val dir = scriptDir()
        val su = fakeSu()
        run(dir, su, emptyList(), suEnv, pty = "-i")
        assertEquals(listOf("-p", "-c"), recorded(su, "su-args").take(2))
    }

    @Test
    fun aMissingSuIsReportedByTheShell() {
        val dir = scriptDir()
        val missing = File(temporaryFolder.root, "missing/su")
        val result = run(dir, missing, emptyList(), suEnv)
        assertTrue(result.exitCode != 0)
    }
}
