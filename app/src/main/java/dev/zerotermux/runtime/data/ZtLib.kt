package dev.zerotermux.runtime.data

import android.content.Context
import dev.zerotermux.common.deleteTree
import dev.zerotermux.common.writeFileAtomic
import dev.zerotermux.runtime.ChrootBind
import dev.zerotermux.runtime.TERMUX_ZT_APPS
import dev.zerotermux.runtime.TERMUX_ZT_APPS_RELATIVE
import java.io.File

/**
 * The plugin script helper library (doc/plugins.md, "Script helpers"): zt.sh ships as an
 * app asset and [install] stages it under the app's files directory, where every session
 * and plugin script launch binds it read-only into the environment. Rootfs guests see it
 * at /opt/zerotermux/lib, Termux guests under the app's apps directory (see
 * [TERMUX_ZT_APPS]), and ZT_PLUGIN_LIB names
 * the file itself so scripts can `. "$ZT_PLUGIN_LIB"`.
 *
 * No engine needs the guest directory pre-created: PRoot and chroot-ng only translate
 * paths, and ruri makes each bind's target itself as root — which it must, since a chroot
 * rootfs belongs to root after the ownership restore and the app could not create it.
 */
internal object ZtLib {

    private const val ASSET_PATH = "zt.sh"
    private const val FILE_NAME = "zt.sh"

    /** The guest directory the library is bound at; Termux keeps it out of the prefix. */
    fun guestDir(termux: Boolean): String =
        if (termux) "$TERMUX_ZT_APPS/lib" else "/opt/zerotermux/lib"

    /**
     * Makes the directories the Termux guest's app directory binds go on: the library
     * directory and the parents of the per-plugin ones, so PRoot never leaves placeholders
     * for them in the files. [envDir] is the environment directory holding usr, home and apps.
     */
    fun ensureTermuxDirectories(envDir: File) {
        for (name in listOf("plugins", "data", "lib")) File(envDir, "$TERMUX_ZT_APPS_RELATIVE/$name").mkdirs()
    }

    /**
     * Removes what the earlier layout left in the prefix: the app's directories were mounted
     * there (`opt/zerotermux`, `var/lib/zerotermux`), and PRoot's placeholders for them, which
     * can have no permissions at all, stop `termux-restore` from clearing `usr`. Nothing else
     * of Termux uses these names. [prefixDir] is the environment's `usr`.
     */
    fun removeLegacyPrefixDirectories(prefixDir: File) {
        for (relative in listOf("opt/zerotermux", "var/lib/zerotermux")) {
            val dir = File(prefixDir, relative)
            if (dir.exists()) deleteTree(dir.toPath())
        }
    }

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
     * Writes the bundled zt.sh under filesDir so launches can bind it. [runtimePaths]
     * runs this before any launch spec is built; a launch without the library is worse
     * than a failed start, so asset or write failures propagate.
     */
    fun install(context: Context) {
        val content = context.assets.open(ASSET_PATH).use { it.readBytes() }
        writeFileAtomic(File(hostDir(context.filesDir), FILE_NAME), content)
    }
}
