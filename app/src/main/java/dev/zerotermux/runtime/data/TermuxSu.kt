package dev.zerotermux.runtime.data

import android.content.Context
import dev.zerotermux.common.writeFileAtomic
import java.io.File

/**
 * `su` in a Termux session (doc/runtime.md, "Runtime engine"): termux-tools' su, plus the
 * com.termux paths for root. In Termux those paths are real directories; here only PRoot
 * shows them, and a root shell runs outside PRoot. `$PREFIX/bin/su` stays termux-tools' own
 * file and the session's PATH is Termux's; PRoot (the PROOT_SU_LAUNCHER patch), when that
 * script runs the Android su, runs [LAUNCHER_NAME] under /system/bin/sh instead. The launcher
 * runs the same su with the native program `libztroot.so` (`app/src/main/cpp/ztroot/`, subcommand `nsexec`),
 * which mounts the environment at the com.termux paths in a private mount namespace and runs
 * the same su again with the caller's arguments. The launcher ships as an app asset; [install]
 * writes it under the app's files directory, where the host shell reads it, and [launcherEnv]
 * names it and the program to PRoot. Neither is bound into the guest.
 */
internal object TermuxSu {

    private const val ASSET_DIR = "termux-su"
    private const val LAUNCHER_NAME = "termux-su.sh"
    private const val ROOT_PROGRAM_NAME = "libztroot.so"

    /** The shell that reads the launcher: the kernel cannot execute a script in the app's files. */
    private const val LAUNCHER_SHELL = "/system/bin/sh"

    /**
     * `<envDir>/.root-used` — written by the root program each time root enters the environment.
     * Files root creates there belong to root, as in Termux, and the app cannot delete them,
     * so an environment with this marker is deleted through su.
     */
    const val ROOT_USED_NAME = ".root-used"

    /** Host directory [install] writes into. */
    fun hostDir(filesDir: File): File = File(filesDir, "zerotermux/bin")

    /**
     * PRoot's variables for a Termux session. [environmentDir] is the host directory holding
     * the environment's usr/, home/, apps/ and tcache/, [nativeLibraryDir] the app's. [magiskSu] says that su is MagiskSU:
     * its second su runs outside the caller's terminal session, so for a call MagiskSU gives
     * a pseudo-terminal the first su needs -i to pass window size changes on. KernelSU rejects
     * that option and runs both su in place on the caller's terminal.
     */
    fun launcherEnv(
        filesDir: File,
        nativeLibraryDir: String,
        environmentDir: File,
        magiskSu: Boolean,
    ): Map<String, String> = buildMap {
        put("PROOT_SU_LAUNCHER_SHELL", LAUNCHER_SHELL)
        put("PROOT_SU_LAUNCHER", File(hostDir(filesDir), LAUNCHER_NAME).path)
        put("PROOT_SU_ENV_DIR", environmentDir.path)
        put("PROOT_SU_ROOT_PROGRAM", "$nativeLibraryDir/$ROOT_PROGRAM_NAME")
        if (magiskSu) put("PROOT_SU_PTY", "-i")
    }

    /**
     * Writes the bundled launcher under filesDir so Termux sessions can run it. Runs with
     * [ZtLib.install] before any launch spec is built; failures propagate like its own.
     */
    fun install(context: Context) {
        val content = context.assets.open("$ASSET_DIR/$LAUNCHER_NAME").use { it.readBytes() }
        writeFileAtomic(File(hostDir(context.filesDir), LAUNCHER_NAME), content)
    }
}
