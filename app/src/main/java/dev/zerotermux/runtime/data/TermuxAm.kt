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
 * script bound over `/system/bin/app_process` renames the app in those arguments and runs the
 * original program, so nothing in the user's packages is changed and an upgrade cannot undo
 * it. `termux-am` is a PATH wrapper because its official form needs the Termux app's socket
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

    /** The program every am command is run by, and the path the wrapper takes over. */
    const val APP_PROCESS_GUEST_PATH = "/system/bin/app_process"

    /** The bind laying the wrapper over the real app_process; PRoot mounts it read-write. */
    fun bind(filesDir: File): ChrootBind = ChrootBind(
        File(TermuxSu.hostDir(filesDir), APP_PROCESS_HOST_NAME).path,
        APP_PROCESS_GUEST_PATH,
        readOnly = true,
    )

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
