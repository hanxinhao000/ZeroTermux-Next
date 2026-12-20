package dev.zerotermux.environment.data

import dev.zerotermux.terminal.data.readTermuxProperties
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption

/** What [clearTermuxTmpDir] did, for the log and the tests. */
internal enum class TmpClear { Cleared, KeptByProperty, NoDirectory, Failed }

/**
 * Official `TermuxShellUtils.clearTermuxTMPDIR(onlyIfExists = true)` for one environment: when
 * the last session is gone, `$PREFIX/tmp` is emptied according to
 * `delete-tmpdir-files-older-than-x-days-on-exit`. Below zero keeps everything; zero clears; any
 * positive value is treated as zero because official disabled the age filter ("until
 * deleteFilesOlderThanXDays() is fixed"). The directory must already exist as a real
 * directory, so a missing one is not created and a symlink (a user's way to opt out of the
 * cleanup, the official comment says) is left alone; entries inside are removed without
 * following links.
 */
internal fun clearTermuxTmpDir(filesDir: File, id: Long): TmpClear {
    val days = readTermuxProperties(filesDir, id).deleteTmpdirFilesOlderThanDaysOnExit
    if (days < 0) return TmpClear.KeptByProperty
    val tmp = File(termuxPrefixDir(filesDir, id), "tmp")
    if (!Files.isDirectory(tmp.toPath(), LinkOption.NOFOLLOW_LINKS)) return TmpClear.NoDirectory
    return try {
        tmp.listFiles()?.forEach { deleteWithoutFollowing(it) } ?: throw IOException("Cannot list ${tmp.path}")
        TmpClear.Cleared
    } catch (e: IOException) {
        android.util.Log.w("TermuxTmp", "could not clear ${tmp.path}", e)
        TmpClear.Failed
    }
}
