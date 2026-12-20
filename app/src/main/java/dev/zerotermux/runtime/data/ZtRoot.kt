package dev.zerotermux.runtime.data

import dev.zerotermux.runtime.LaunchSpec
import dev.zerotermux.runtime.RuntimePaths
import java.io.File

/**
 * Specs that run subcommands of `libztroot.so` (app/src/main/cpp/ztroot/) as root. The
 * program receives its arguments in argv; the only quoting left is the one su's own shell
 * needs to read the command line from stdin, where every mainstream su reads it (`-c` is
 * handled differently by each).
 */
internal object ZtRoot {

    const val PROGRAM_NAME = "libztroot.so"

    /** One subcommand with its arguments; [guards] become `--guard DIRECTORY` pairs. */
    data class Command(
        val name: String,
        val args: List<String> = emptyList(),
        val guards: List<String> = emptyList(),
    )

    fun programPath(paths: RuntimePaths): String = "${paths.nativeLibraryDir}/$PROGRAM_NAME"

    /** The shell words of [command] behind the program path. */
    fun commandLine(paths: RuntimePaths, command: Command): String =
        commandLine(programPath(paths), command)

    /** The shell words of [command] behind an explicit program path. */
    fun commandLine(program: String, command: Command): String {
        val words = mutableListOf(program, command.name)
        command.guards.forEach { words += listOf("--guard", it) }
        words += command.args
        return words.joinToString(" ") { ChrootLaunch.shellQuote(it) }
    }

    /**
     * su running [commands] in order, stopping at the first failure; the script's exit
     * status is the failing (or last) command's. Null without su.
     */
    fun spec(paths: RuntimePaths, vararg commands: Command, mountMaster: Boolean = true): LaunchSpec? {
        require(commands.isNotEmpty()) { "no command" }
        if (paths.suPath == null) return null
        val line = commands.joinToString(" && ") { commandLine(paths, it) }
        return ChrootLaunch.suScriptSpec(
            paths,
            if (commands.size == 1) "exec $line\n" else "$line\n",
            mountMaster,
        )
    }

    /**
     * [script] with its closing `exec` line routed through `exec-record`: the process that
     * keeps the engine's pid writes "<pid> <start time>" to [record] and creates [ready]
     * right before it replaces itself with the engine. Every su launch spec ends in such
     * an exec line, which is what lets the recording replace the shell's own bookkeeping.
     */
    fun recordExec(program: String, script: String, record: File, ready: File): String {
        require(script.endsWith("\n")) { "a su script ends with a newline" }
        val body = script.removeSuffix("\n")
        val cut = body.lastIndexOf('\n') + 1
        val last = body.substring(cut)
        require(last.startsWith("exec ")) { "a su script ends with an exec line: $last" }
        val prefix = commandLine(
            program,
            Command("exec-record", listOf(record.path, "--ready", ready.path, "--")),
        )
        return body.substring(0, cut) + "exec " + prefix + " " + last.removePrefix("exec ") + "\n"
    }

    /** `exec`ing kill-session: signal [pids] and the recorded engine, optionally verifying it is gone. */
    fun killSessionScript(
        program: String,
        signal: Int,
        pids: Collection<Long>,
        engine: Pair<Long, Long>?,
        verify: Boolean,
    ): String {
        val args = mutableListOf("--signal", signal.toString())
        if (verify) args += "--verify"
        if (engine != null) args += listOf("--pid", engine.first.toString(), "--start-time", engine.second.toString())
        pids.forEach { args += it.toString() }
        return "exec " + commandLine(program, Command("kill-session", args)) + "\n"
    }
}
