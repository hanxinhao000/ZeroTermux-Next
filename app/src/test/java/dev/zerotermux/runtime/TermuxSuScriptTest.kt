package dev.zerotermux.runtime

import dev.zerotermux.runtime.data.BUILTIN_SU_PASSTHROUGH_PATHS
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Runs the Termux `su` wrapper asset with the host's sh. Its Android su lookup is swapped for
 * paths in a temporary folder, after the lookup itself is checked against termux-tools; the
 * fake su records what the wrapper hands it.
 */
class TermuxSuScriptTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val wrapper: String = generateSequence(File("").absoluteFile) { it.parentFile }
        .map { File(it, "src/main/assets/termux-su/su") }
        .first { it.isFile }
        .readText()

    /** termux-tools 1.48.0, scripts/su.in: the su paths it tries, in order. */
    private val termuxToolsLookup = listOf(
        "/debug_ramdisk/su", "/sbin/su", "/system/sbin/su", "/system/bin/su",
        "/system/xbin/su", "/su/bin/su", "/magisk/.core/bin/su",
    )

    private val lookupLine = "for p in ${termuxToolsLookup.joinToString(" ")}\n"

    private data class Run(val exitCode: Int, val stdout: String, val stderr: String)

    /** Runs the wrapper with [suPaths] in place of the lookup, in a cleared environment. */
    private fun run(suPaths: List<String>, args: List<String>, env: Map<String, String>): Run {
        assertTrue(wrapper.contains(lookupLine))
        val script = File(temporaryFolder.root, "su-wrapper")
        script.writeText(wrapper.replace(lookupLine, "for p in ${suPaths.joinToString(" ")}\n"))
        val process = ProcessBuilder(listOf("/bin/sh", script.path) + args)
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
     * runs the command string it got for -c with a recorder in place of /system/bin/sh, so
     * the test sees the arguments termux-root.sh would get. It names programs by absolute
     * path because it runs with termux-tools' PATH, which the host does not have.
     */
    private fun fakeSu(): File {
        val dir = temporaryFolder.newFolder()
        val recorder = File(dir, "recorder").apply {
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
                eval "exec '${recorder.path}' ${'$'}{1#exec /system/bin/sh }"
                """.trimIndent() + "\n",
            )
            setExecutable(true)
        }
    }

    private fun recorded(su: File, name: String): List<String> =
        File(su.parentFile, name).readText().split('\u0000').dropLast(1)

    private fun recordedEnv(su: File): Map<String, String> =
        File(su.parentFile, "su-env").readLines().filter { "=" in it }
            .associate { it.substringBefore("=") to it.substringAfter("=") }

    private val sessionEnv = mapOf(
        "ZT_TERMUX_ENV_DIR" to "/data/user/0/dev.zerotermux/files/environments/7",
        "ZT_TERMUX_ROOT" to "/data/user/0/dev.zerotermux/files/zerotermux/bin/termux-root.sh",
        "PATH" to "/usr/bin:/bin",
        "HOME" to "/data/data/com.termux/files/home",
        // Set but empty: the host's sh would itself try to preload a named library.
        "LD_PRELOAD" to "",
        "LD_LIBRARY_PATH" to "/x/lib",
    )

    @Test
    fun everyPathTheWrapperTriesIsPassedThroughPRoot() {
        assertTrue(BUILTIN_SU_PASSTHROUGH_PATHS.containsAll(termuxToolsLookup))
    }

    @Test
    fun withoutSuItPrintsTermuxToolsMessageAndFails() {
        val missing = File(temporaryFolder.root, "missing/su").path
        val result = run(listOf(missing), emptyList(), sessionEnv)
        assertEquals(1, result.exitCode)
        assertEquals(
            "No su program found on this device. Termux\n" +
                "does not supply tools for rooting, see e.g.\n" +
                "http://www.androidcentral.com/root for\n" +
                "information about rooting Android.\n",
            result.stdout,
        )
        assertEquals("", result.stderr)
    }

    @Test
    fun itRunsTheFirstExecutableSu() {
        val notExecutable = File(temporaryFolder.root, "plain-su").apply { writeText("") }
        val su = fakeSu()
        val result = run(listOf(notExecutable.path, su.path, fakeSu().path), listOf("-c", "id"), sessionEnv)
        assertEquals(0, result.exitCode)
        assertEquals(su.path, recorded(su, "launcher-args")[3])
    }

    @Test
    fun suRunsTheLauncherWithTheCallersArgumentsUnchanged() {
        val su = fakeSu()
        val args = listOf("-c", "printf '%s|' \"it's\" 'a b' '\$HOME'", "", "'", "--", "-i x", "\\n")
        val result = run(listOf(su.path), args, sessionEnv)
        assertEquals(result.stderr, 0, result.exitCode)
        val suArgs = recorded(su, "su-args")
        assertEquals(listOf("-p", "-c"), suArgs.take(2))
        assertEquals(3, suArgs.size)
        val launcherArgs = recorded(su, "launcher-args")
        assertEquals(
            listOf(sessionEnv.getValue("ZT_TERMUX_ROOT"), sessionEnv.getValue("ZT_TERMUX_ENV_DIR")),
            launcherArgs.take(2),
        )
        // The caller's directory, which the host may spell through a symbolic link.
        assertEquals(temporaryFolder.root.canonicalPath, File(launcherArgs[2]).canonicalPath)
        assertEquals(listOf(su.path) + args, launcherArgs.drop(3))
    }

    @Test
    fun suGetsTermuxToolsPathAndTheSessionEnvironmentWithoutTheWrapperVariables() {
        val su = fakeSu()
        run(listOf(su.path), emptyList(), sessionEnv + ("ZT_ANDROID_SU_PTY" to "-i"))
        val env = recordedEnv(su)
        assertEquals("/debug_ramdisk:/sbin:/sbin/su:/su/bin:/su/xbin:/system/bin:/system/xbin", env["PATH"])
        assertEquals("/data/data/com.termux/files/home", env["HOME"])
        for (name in listOf("LD_PRELOAD", "LD_LIBRARY_PATH", "ZT_TERMUX_ENV_DIR", "ZT_TERMUX_ROOT", "ZT_ANDROID_SU_PTY")) {
            assertFalse(name, env.containsKey(name))
        }
    }

    @Test
    fun magiskSuGetsNoPseudoTerminalWhenStdinIsNotATerminal() {
        // stdin here is a pipe; with a terminal, an interactive call would get -i first.
        val su = fakeSu()
        run(listOf(su.path), emptyList(), sessionEnv + ("ZT_ANDROID_SU_PTY" to "-i"))
        assertEquals(listOf("-p", "-c"), recorded(su, "su-args").take(2))
    }

    @Test
    fun withoutTheSessionVariablesItFailsBeforeRunningSu() {
        val su = fakeSu()
        val result = run(listOf(su.path), emptyList(), sessionEnv - "ZT_TERMUX_ROOT")
        assertNotEquals(0, result.exitCode)
        assertTrue(result.stderr, result.stderr.contains("ZT_TERMUX_ROOT"))
        assertFalse(File(su.parentFile, "su-args").exists())
    }
}
