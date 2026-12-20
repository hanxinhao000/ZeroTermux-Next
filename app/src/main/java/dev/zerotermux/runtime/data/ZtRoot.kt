package dev.zerotermux.runtime.data

import dev.zerotermux.runtime.LaunchSpec
import dev.zerotermux.runtime.RuntimePaths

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
    fun commandLine(paths: RuntimePaths, command: Command): String {
        val words = mutableListOf(programPath(paths), command.name)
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
}
