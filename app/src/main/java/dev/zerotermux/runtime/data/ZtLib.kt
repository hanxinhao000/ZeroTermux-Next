package dev.zerotermux.runtime.data

import android.content.Context
import dev.zerotermux.common.writeFileAtomic
import dev.zerotermux.runtime.ChrootBind
import dev.zerotermux.runtime.TERMUX_PREFIX
import java.io.File
import java.nio.file.Files

/**
 * The plugin script helper library (doc/plugins.md, "Script helpers"): zt.sh ships as an
 * app asset and [install] stages it under the app's files directory, where every session
 * and plugin script launch binds it read-only into the environment. Rootfs guests see it
 * at /opt/zerotermux/lib, Termux guests inside their bound prefix, and ZT_PLUGIN_LIB names
 * the file itself so scripts can `. "$ZT_PLUGIN_LIB"`.
 */
internal object ZtLib {

    private const val ASSET_PATH = "zt.sh"
    private const val FILE_NAME = "zt.sh"

    /** The guest directory the library is bound at; Termux keeps it inside the bound prefix. */
    fun guestDir(termux: Boolean): String =
        if (termux) "$TERMUX_PREFIX/opt/zerotermux/lib" else "/opt/zerotermux/lib"

    /** The ZT_PLUGIN_LIB value inside a Termux or rootfs guest. */
    fun guestFile(termux: Boolean): String = "${guestDir(termux)}/$FILE_NAME"

    /** Host directory [install] writes into; bound into every guest at [guestDir]. */
    fun hostDir(filesDir: File): File = File(filesDir, "zerotermux/lib")

    /** The bind mounting [hostDir] at the guest's library directory. */
    fun bind(filesDir: File, termux: Boolean): ChrootBind =
        ChrootBind(hostDir(filesDir).path, guestDir(termux), readOnly = true)

    /** The ZT_PLUGIN_LIB environment pair for a Termux or rootfs guest. */
    fun env(termux: Boolean): Pair<String, String> = "ZT_PLUGIN_LIB" to guestFile(termux)

    /**
     * Creates the guest library directory inside a rootfs so engines that bind-mount
     * (chroot, chroot-ng) find their mountpoint; PRoot path translation does not need it
     * and simply covers the directory with the bind.
     */
    fun ensureGuestDir(rootfsDir: File) {
        Files.createDirectories(File(rootfsDir, guestDir(termux = false).removePrefix("/")).toPath())
    }

    /**
     * Writes the bundled zt.sh under filesDir so launches can bind it. [runtimePaths]
     * runs this before any launch spec is built; a launch without the library is worse
     * than a failed start, so asset or write failures propagate.
     */
    fun install(context: Context) {
        val content = context.assets.open(ASSET_PATH).use { it.readBytes() }
        writeFileAtomic(File(hostDir(context.filesDir), FILE_NAME), content)
    }
}
