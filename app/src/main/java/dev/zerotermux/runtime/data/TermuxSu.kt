package dev.zerotermux.runtime.data

import android.content.Context
import dev.zerotermux.common.writeFileAtomic
import dev.zerotermux.runtime.ChrootBind
import dev.zerotermux.runtime.TERMUX_PREFIX
import java.io.File

/**
 * `su` in a Termux session (doc/runtime.md, "Runtime engine"): a wrapper script enters the
 * same Termux environment as root. The wrapper and the launcher root runs ship as app
 * assets; [install] stages them under the app's files directory, every Termux session binds
 * that directory inside the prefix and puts it first on PATH, and [env] gives the wrapper
 * the host paths root needs, since root runs outside PRoot and sees no guest paths.
 *
 * Only the session's PATH points here: `$PREFIX/bin/su` from termux-tools and the Android
 * su paths stay as they are, still giving the Android root shell.
 */
internal object TermuxSu {

    private const val ASSET_DIR = "termux-su"
    private const val WRAPPER_NAME = "su"
    private const val LAUNCHER_NAME = "termux-root.sh"

    /**
     * `<envDir>/.root-used` — written by the launcher each time root enters the environment.
     * Root processes can outlive the session and leave files the app cannot delete, so an
     * environment with this marker is deleted through su.
     */
    const val ROOT_USED_NAME = ".root-used"

    /** The guest directory the scripts are bound at, first on a Termux session's PATH. */
    const val GUEST_DIR = "$TERMUX_PREFIX/opt/zerotermux/bin"

    /** Host directory [install] writes into. */
    fun hostDir(filesDir: File): File = File(filesDir, "zerotermux/bin")

    /** The bind mounting [hostDir] at [GUEST_DIR]; PRoot mounts it read-write. */
    fun bind(filesDir: File): ChrootBind = ChrootBind(hostDir(filesDir).path, GUEST_DIR, readOnly = true)

    /**
     * The session variables the wrapper reads. [environmentDir] is the host directory holding
     * the environment's usr/, home/ and tcache/. [suPaths] are the Android su locations PRoot
     * passes through; the wrapper runs the first executable one when it is called, because
     * KernelSU shows su only to an authorized uid and that can change while the session runs.
     * [magiskSu] says that su is MagiskSU, which gives `-c` a pseudo-terminal only with -i;
     * KernelSU rejects that option and keeps the caller's terminal anyway.
     */
    fun env(
        filesDir: File,
        environmentDir: File,
        suPaths: List<String>,
        magiskSu: Boolean,
    ): Map<String, String> = buildMap {
        put("PATH", "$GUEST_DIR:$TERMUX_PREFIX/bin")
        put("ZT_TERMUX_ENV_DIR", environmentDir.path)
        put("ZT_TERMUX_ROOT", File(hostDir(filesDir), LAUNCHER_NAME).path)
        put("ZT_ANDROID_SU_PATHS", suPaths.joinToString(":"))
        if (magiskSu) put("ZT_ANDROID_SU_PTY", "-i")
    }

    /**
     * Writes the bundled scripts under filesDir so Termux sessions can bind them. Runs with
     * [ZtLib.install] before any launch spec is built; failures propagate like its own.
     */
    fun install(context: Context) {
        for (name in listOf(WRAPPER_NAME, LAUNCHER_NAME)) {
            val content = context.assets.open("$ASSET_DIR/$name").use { it.readBytes() }
            writeFileAtomic(File(hostDir(context.filesDir), name), content, executable = true)
        }
    }
}
