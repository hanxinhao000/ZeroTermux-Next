package dev.zerotermux.runtime.data

import android.content.Context
import dev.zerotermux.common.writeFileAtomic
import dev.zerotermux.runtime.ChrootBind
import java.io.File

/**
 * Termux apps in a Termux session (doc/runtime.md, "Runtime engine"): the official packages
 * name the apps they talk to as com.termux and com.termux.*, while the apps installed next to
 * this one are dev.zerotermux and dev.zerotermux.*.
 *
 * Every command of termux-api, termux-tools and termux-am reaches an app through the official
 * `am`, which ends in `/system/bin/app_process ... com.termux.termuxam.Am ARGS`. The wrapper
 * script bound over that program renames the app in those arguments and runs the original,
 * which is bound a second time under another name because the bind hides it. Nothing in the
 * user's packages is changed, so an upgrade cannot undo it. `termux-am` is a PATH wrapper because its official form needs the Termux app's socket
 * server, which this app does not run.
 *
 * The scripts are staged next to the `su` wrapper: that directory is already bound into every
 * Termux session and first on its PATH (see [TermuxSu]).
 */
internal object TermuxAm {

    private const val ASSET_DIR = "termux-am"
    private const val APP_PROCESS_ASSET = "app_process"
    private const val TERMUX_AM_NAME = "termux-am"

    /** The wrapper's name in [TermuxSu.hostDir]; the bind gives it the real program's path. */
    private const val APP_PROCESS_HOST_NAME = "zt-app-process"

    /** The program every am command is run by. */
    const val APP_PROCESS_PATH = "/system/bin/app_process"

    /** Where the wrapper finds the original program; the script names the same path. */
    const val REAL_APP_PROCESS_GUEST_PATH = "/system/bin/zt-app-process-real"

    /**
     * The binds that lay the wrapper over the real program and keep the real one reachable;
     * PRoot mounts them read-write. [appProcess] is a link to app_process64 or app_process32,
     * and PRoot puts a bind where the link leads, so that file is what is replaced.
     */
    fun binds(filesDir: File, appProcess: File = File(APP_PROCESS_PATH)): List<ChrootBind> {
        val real = appProcess.canonicalFile
        return listOf(
            ChrootBind(File(TermuxSu.hostDir(filesDir), APP_PROCESS_HOST_NAME).path, real.path, readOnly = true),
            ChrootBind(real.path, REAL_APP_PROCESS_GUEST_PATH, readOnly = true),
        )
    }

    /** Writes the bundled scripts for Termux sessions to bind; failures propagate like [TermuxSu.install]'s. */
    fun install(context: Context) {
        val dir = TermuxSu.hostDir(context.filesDir)
        for ((asset, name) in listOf(
            APP_PROCESS_ASSET to APP_PROCESS_HOST_NAME,
            TERMUX_AM_NAME to TERMUX_AM_NAME,
        )) {
            val content = context.assets.open("$ASSET_DIR/$asset").use { it.readBytes() }
            writeFileAtomic(File(dir, name), content, executable = true)
        }
    }
}
