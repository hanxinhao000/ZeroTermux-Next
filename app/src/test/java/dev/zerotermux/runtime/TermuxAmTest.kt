package dev.zerotermux.runtime

import dev.zerotermux.runtime.data.TermuxAm
import dev.zerotermux.termux.TermuxPackageMapping
import dev.zerotermux.verify.runTestProcess
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * The app_process wrapper and the termux-am wrapper (doc/runtime.md, "Runtime engine"), run as
 * the shell scripts they are, against a stand-in for the real program that prints the
 * arguments it receives.
 */
class TermuxAmTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private fun asset(name: String): File =
        generateSequence(File("").absoluteFile) { it.parentFile }
            .map { File(it, "src/main/assets/termux-am/$name") }
            .first { it.isFile }

    /** A stand-in program that prints [label], then one bracketed line per argument, so empty and spaced ones stay visible. */
    private fun fakeProgram(file: File, label: String): File = file.apply {
        parentFile?.mkdirs()
        writeText(
            "#!${shellPath()}\nprintf '%s\\n' \"$label\"\nfor a in \"\$@\"; do printf '[%s]\\n' \"\$a\"; done\n",
        )
        setExecutable(true)
    }

    /** Runs the wrapper in place of /system/bin/app_process with [args]; returns what the real program got. */
    private fun appProcess(vararg args: String): List<String> = appProcessIn(null, *args)

    /** [appProcess] in a session of the environment at [environmentDir], as the app sets it up. */
    private fun appProcessIn(environmentDir: String?, vararg args: String): List<String> {
        val real = fakeProgram(File(temporaryFolder.root, "real-app-process.sh"), "real")
        val text = asset("app_process").readText()
        val pointed = text.replace("real=/system/bin/app_process64", "real=${real.absolutePath}")
        assertTrue("the script names the real program", pointed != text)
        val script = File(temporaryFolder.root, "app_process").apply { writeText(pointed) }
        val result = runTestProcess(
            listOf(shellPath(), script.absolutePath) + args,
            mergeStderr = true,
            environment = if (environmentDir == null) emptyMap() else mapOf("ZT_TERMUX_ENV_DIR" to environmentDir),
        )
            ?: error("sh did not start")
        assertEquals(result.stdout, 0, result.exitCode)
        val lines = result.stdout.lines().filter { it.isNotEmpty() }
        assertEquals("the real program ran", "real", lines.first())
        return lines.drop(1).map { it.removePrefix("[").removeSuffix("]") }
    }

    private fun shellPath(): String {
        val sh = listOf("/bin/sh", "/usr/bin/sh").firstOrNull { File(it).canExecute() }
        assumeTrue("needs a POSIX sh", sh != null)
        return sh!!
    }

    private val amHead = listOf("-Xnoimage-dex2oat", "/", "com.termux.termuxam.Am")

    private fun am(vararg args: String): List<String> = appProcess(*amHead.toTypedArray(), *args)

    private fun amArgs(vararg args: String): List<String> = am(*args).drop(amHead.size)

    private val environmentDir = "/data/user/0/dev.zerotermux/files/environments/7"

    private fun amArgsIn(vararg args: String): List<String> =
        appProcessIn(environmentDir, *amHead.toTypedArray(), *args).drop(amHead.size)

    // region Mapping

    @Test
    fun termuxApiBroadcastGoesToTheApiApp() {
        // The shape termux-api-broadcast gives am for termux-battery-status.
        val given = arrayOf(
            "broadcast", "--user", "0", "-n", "com.termux.api/.TermuxApiReceiver",
            "--es", "socket_input", "com.termux.api://listen-1234",
            "--es", "socket_output", "com.termux.api://out-1234",
            "--es", "api_method", "BatteryStatus",
            "--ei", "api_server_pid", "42", "--el", "api_server_starttime", "7", "--ei", "api_server_uid", "10200",
        )
        val expected = given.toMutableList().also { it[4] = "dev.zerotermux.api/.TermuxApiReceiver" }
        // The socket names are the client's own and stay as they are.
        assertEquals(expected, amArgs(*given))
    }

    @Test
    fun aClassNamedInFullMovesWithItsPackage() {
        // termux-open.
        assertEquals(
            listOf(
                "broadcast", "--user", "0", "-a", "android.intent.action.VIEW",
                "-n", "dev.zerotermux/dev.zerotermux.app.TermuxOpenReceiver",
                "--ez", "chooser", "true", "-d", "/data/data/com.termux/files/home/a b.txt",
            ),
            amArgs(
                "broadcast", "--user", "0", "-a", "android.intent.action.VIEW",
                "-n", "com.termux/com.termux.app.TermuxOpenReceiver",
                "--ez", "chooser", "true", "-d", "/data/data/com.termux/files/home/a b.txt",
            ),
        )
    }

    @Test
    fun theActionAndTheFinalPackageOfAReloadAreMapped() {
        // termux-reload-settings.
        assertEquals(
            listOf("broadcast", "--user", "0", "-a", "dev.zerotermux.app.reload_style", "dev.zerotermux"),
            amArgs("broadcast", "--user", "0", "-a", "com.termux.app.reload_style", "com.termux"),
        )
    }

    @Test
    fun serviceCommandsAndLongOptionsAreMapped() {
        assertEquals(
            listOf("startservice", "-n", "dev.zerotermux.api/.KeepAliveService"),
            amArgs("startservice", "-n", "com.termux.api/.KeepAliveService"),
        )
        assertEquals(
            listOf("stopservice", "--component", "dev.zerotermux.api/.KeepAliveService"),
            amArgs("stopservice", "--component", "com.termux.api/.KeepAliveService"),
        )
        assertEquals(
            listOf("start", "-a", "android.intent.action.MAIN", "-p", "dev.zerotermux.x11"),
            amArgs("start", "-a", "android.intent.action.MAIN", "-p", "com.termux.x11"),
        )
    }

    @Test
    fun aComponentGivenWithoutAnOptionIsMapped() {
        assertEquals(
            listOf("start", "--user", "0", "dev.zerotermux/.app.TermuxActivity"),
            amArgs("start", "--user", "0", "com.termux/.app.TermuxActivity"),
        )
    }

    // endregion

    // region What stays

    @Test
    fun otherAppsStayWhatTheyAre() {
        for (given in listOf(
            arrayOf("start", "-n", "org.example/.Main"),
            arrayOf("start", "-n", "com.termuxfoo/.Main"),
            arrayOf("start", "-n", "com.example.com.termux/.Main"),
            // Not the package/class form of a component: never changed by half.
            arrayOf("start", "-n", "com.termux.api"),
            // A class named com.termux.* belongs to its own package, not to Termux.
            arrayOf("broadcast", "-n", "com.example/com.termux.Receiver"),
            arrayOf("start", "-p", "com.termux2"),
            arrayOf("start", "com.termuxfoo"),
        )) {
            assertEquals(given.toList(), amArgs(*given))
        }
    }

    @Test
    fun valuesOfOtherOptionsStay() {
        val given = arrayOf(
            "start", "-c", "com.termux.api", "-t", "com.termux",
            "-d", "content://com.termux.files/file", "-i", "com.termux", "-f", "0x10",
            "--es", "pkg", "com.termux", "--ez", "k", "com.termux.api", "--eia", "k", "com.termux",
            "--es", "path", "/data/data/com.termuxfoo/files/x",
        )
        assertEquals(given.toList(), amArgs(*given))
    }

    @Test
    fun actionsPermissionsAndExtraKeysAreMapped() {
        assertEquals(
            listOf(
                "broadcast", "-a", "dev.zerotermux.RUN_COMMAND", "--receiver-permission", "dev.zerotermux.permission.RUN_COMMAND",
                "--es", "dev.zerotermux.RUN_COMMAND_PATH", "com.termux.value", "--ez", "dev.zerotermux.RUN_COMMAND_BACKGROUND", "true",
                "--esn", "dev.zerotermux.nothing", "-a", "android.intent.action.VIEW",
            ),
            amArgs(
                "broadcast", "-a", "com.termux.RUN_COMMAND", "--receiver-permission", "com.termux.permission.RUN_COMMAND",
                "--es", "com.termux.RUN_COMMAND_PATH", "com.termux.value", "--ez", "com.termux.RUN_COMMAND_BACKGROUND", "true",
                "--esn", "com.termux.nothing", "-a", "android.intent.action.VIEW",
            ),
        )
    }

    // endregion

    // region Files

    @Test
    fun filesOfTheEnvironmentAreNamedByTheirRealDirectory() {
        assertEquals(
            listOf(
                "broadcast", "-n", "dev.zerotermux.api/.TermuxApiReceiver",
                "--es", "file", "$environmentDir/home/photo.jpg",
                "--esa", "paths", "$environmentDir/usr/tmp/a,/sdcard/b,$environmentDir/tcache/c",
                "--es", "dir", environmentDir, "--es", "other", "/data/data/com.termuxfoo/files/x",
                "-d", "$environmentDir/home/doc.txt",
            ),
            amArgsIn(
                "broadcast", "-n", "com.termux.api/.TermuxApiReceiver",
                "--es", "file", "/data/data/com.termux/files/home/photo.jpg",
                "--esa", "paths", "/data/data/com.termux/files/usr/tmp/a,/sdcard/b,/data/data/com.termux/cache/c",
                "--es", "dir", "/data/data/com.termux/files", "--es", "other", "/data/data/com.termuxfoo/files/x",
                "-d", "/data/data/com.termux/files/home/doc.txt",
            ),
        )
    }

    @Test
    fun filesStayWhenNoEnvironmentIsKnown() {
        val given = arrayOf("broadcast", "--es", "file", "/data/data/com.termux/files/home/photo.jpg")
        assertEquals(given.toList(), amArgs(*given))
    }

    // endregion

    // region What stays, continued

    @Test
    fun aDataUriIsNeverTreatedAsAnApp() {
        assertEquals(
            listOf("start", "-a", "android.intent.action.VIEW", "https://com.termux/x"),
            amArgs("start", "-a", "android.intent.action.VIEW", "https://com.termux/x"),
        )
        assertEquals(
            listOf("start", "intent:#Intent;package=com.termux;end"),
            amArgs("start", "intent:#Intent;package=com.termux;end"),
        )
    }

    @Test
    fun commandsThatDoNotStartAnIntentAreNotMapped() {
        for (given in listOf(
            arrayOf("force-stop", "com.termux"),
            arrayOf("kill", "com.termux.api"),
            arrayOf("instrument", "-w", "com.termux/.Runner"),
            arrayOf("--version"),
            arrayOf("--help"),
            arrayOf("-n", "com.termux/.Main"),
        )) {
            assertEquals(given.toList(), amArgs(*given))
        }
    }

    @Test
    fun anOptionTheScriptDoesNotKnowKeepsTheFinalArgumentButNotTheExplicitOnes() {
        // An unknown option may take a value that would look like the app: only the final,
        // option-less argument is left alone, an explicit -n is still the component.
        assertEquals(
            listOf("broadcast", "--unheard-of", "com.termux", "-n", "dev.zerotermux/.R", "com.termux"),
            amArgs("broadcast", "--unheard-of", "com.termux", "-n", "com.termux/.R", "com.termux"),
        )
    }

    // endregion

    // region Arguments and other programs

    @Test
    fun argumentsArriveExactlyAsTheyWereGiven() {
        val given = arrayOf(
            "broadcast", "-n", "com.termux.api/.TermuxApiReceiver",
            "--es", "text", "two  spaces", "--es", "empty", "", "--es", "glob", "*", "--es", "q", "it's \"q\" \$x `y`",
            "--es", "dash", "-n",
        )
        val expected = given.toMutableList().also { it[2] = "dev.zerotermux.api/.TermuxApiReceiver" }
        assertEquals(expected, amArgs(*given))
    }

    @Test
    fun theVmOptionsAndClassComeThroughUnchanged() {
        assertEquals(amHead, am("--version").take(amHead.size))
    }

    @Test
    fun anotherProgramRunsWithItsArgumentsUntouched() {
        val given = arrayOf("-Xnoimage-dex2oat", "/", "org.example.Main", "broadcast", "-n", "com.termux/.R", "com.termux")
        assertEquals(given.toList(), appProcess(*given))
    }

    @Test
    fun noArgumentsRunTheRealProgram() {
        assertEquals(emptyList<String>(), appProcess())
    }

    // endregion

    // region termux-am

    private fun termuxAm(vararg args: String): List<String> {
        val prefix = temporaryFolder.newFolder()
        fakeProgram(File(prefix, "bin/am"), "am")
        fakeProgram(File(prefix, "bin/termux-am"), "official")
        val result = runTestProcess(
            listOf(shellPath(), asset("termux-am").absolutePath) + args,
            mergeStderr = true,
            environment = mapOf("PREFIX" to prefix.absolutePath),
        ) ?: error("sh did not start")
        assertEquals(result.stdout, 0, result.exitCode)
        return result.stdout.lines().filter { it.isNotEmpty() }
    }

    @Test
    fun termuxAmRunsTheCommandAsAm() {
        assertEquals(
            listOf("am", "[start]", "[-n]", "[com.termux.api/.Main]", "[a b]"),
            termuxAm("start", "-n", "com.termux.api/.Main", "a b"),
        )
    }

    @Test
    fun termuxAmKeepsItsOwnOptionsAndAskingForAmHelp() {
        assertEquals(listOf("official"), termuxAm())
        assertEquals(listOf("official", "[--version]"), termuxAm("--version"))
        assertEquals(listOf("official", "[-h]"), termuxAm("-h"))
        assertEquals(listOf("official", "[--help]"), termuxAm("--help"))
        assertEquals(listOf("am", "[--help]"), termuxAm("--am-help"))
    }

    // endregion

    // region Kotlin rules

    @Test
    fun theScriptDoesWhatTheKotlinRulesDo() {
        val cases = listOf(
            listOf("broadcast", "--user", "0", "-n", "com.termux.api/.TermuxApiReceiver", "--es", "api_method", "Toast"),
            listOf("broadcast", "-a", "com.termux.app.reload_style", "com.termux"),
            listOf("broadcast", "-n", "com.termux/com.termux.app.TermuxOpenReceiver", "--ez", "chooser", "true", "-d", "/data/data/com.termux/files/home/a b"),
            listOf("start", "-a", "android.intent.action.VIEW", "-d", "https://com.termux/x", "com.termux.x11"),
            listOf("startservice", "-n", "com.termux.api/.KeepAliveService"),
            listOf("stopservice", "--component", "com.example/com.termux.Y"),
            listOf("start", "-p", "com.termuxfoo", "-c", "com.termux", "--es", "k", "com.termux"),
            listOf("broadcast", "--es", "com.termux.K", "/data/data/com.termux/files/x", "--esa", "p", "/data/data/com.termux/cache/a,/b"),
            listOf("broadcast", "--ei", "com.termux.K", "/data/data/com.termux/files/x", "--receiver-permission", "com.termux.permission.X"),
            listOf("broadcast", "--unknown", "com.termux", "-n", "com.termux/.R", "com.termux"),
            listOf("start", "intent:#Intent;package=com.termux;end"),
            listOf("force-stop", "com.termux"),
            listOf("--version"),
            listOf("broadcast", "--es", "t", "", "--es", "u", "x y"),
        )
        for (case in cases) {
            for (dir in listOf(null, environmentDir)) {
                assertEquals(
                    "$case in $dir",
                    TermuxPackageMapping.amArguments(case, dir),
                    appProcessIn(dir, *amHead.toTypedArray(), *case.toTypedArray()).drop(amHead.size),
                )
            }
        }
    }

    // endregion

    // region Installation

    @Test
    fun theBindLaysTheWrapperOverTheRealProgram() {
        val bind = TermuxAm.bind(File("/data/user/0/dev.zerotermux/files"))
        assertEquals("/data/user/0/dev.zerotermux/files/zerotermux/bin/zt-app-process", bind.hostPath)
        assertEquals("/system/bin/app_process", bind.guestPath)
    }

    // endregion
}
