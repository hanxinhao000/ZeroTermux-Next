package dev.zerotermux.files.data

import android.content.Context
import android.os.Environment
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.data.defaultTermuxEnvironment
import dev.zerotermux.environment.data.termuxEnvDir
import dev.zerotermux.environment.data.termuxHomeDir
import dev.zerotermux.environment.data.termuxPrefixDir
import dev.zerotermux.files.TERMUX_FILE_EDITOR
import dev.zerotermux.files.TERMUX_GUEST_FILES_ROOT
import dev.zerotermux.files.TERMUX_URL_OPENER
import dev.zerotermux.terminal.TermuxProperties
import dev.zerotermux.terminal.data.readTermuxProperties
import java.io.File

private const val GUEST_STORAGE_ROOT = "/storage/emulated/0"

/** One Termux environment's host directories and the guest paths outside callers use for them. */
internal class TermuxFileAccess(
    private val filesDir: File,
    val environment: LinuxEnvironment,
    private val storageDir: File?,
) {
    val home: File = termuxHomeDir(filesDir, environment.id)

    /**
     * Guest paths to host files: the environment's home, prefix and apps directory, and phone
     * storage, which `~/storage` links point into. Anything outside them is not shareable, which
     * is the official provider's "files dir or external storage" rule.
     */
    private val fileSystem: LocalFileSystem = LocalFileSystem(
        mounts = buildMap {
            put("$TERMUX_GUEST_FILES_ROOT/home", home)
            put("$TERMUX_GUEST_FILES_ROOT/usr", termuxPrefixDir(filesDir, environment.id))
            put("$TERMUX_GUEST_FILES_ROOT/apps", File(termuxEnvDir(filesDir, environment.id), "apps"))
            if (storageDir != null) {
                put(GUEST_STORAGE_ROOT, storageDir)
                put(LocalFileSystem.PHONE_STORAGE_ROOT, storageDir)
            }
        },
        top = TERMUX_GUEST_FILES_ROOT,
        startDirectory = { "$TERMUX_GUEST_FILES_ROOT/home" },
        guestSymlinkSemantics = true,
    )

    /** The host file a guest path names, or null when it is outside what outside callers may reach. */
    fun hostFile(guestPath: String): File? = fileSystem.hostFileOf(guestPath)

    /** The environment's `termux.properties`, read from disk on each call so a reload is seen at once. */
    fun properties(): TermuxProperties = readTermuxProperties(home, termuxPrefixDir(filesDir, environment.id))

    /** Whether the environment's `allow-external-apps` property is true. */
    fun externalAppsAllowed(): Boolean = properties().allowExternalApps

    companion object {
        /** The environment outside callers act on, or null when no Termux environment is installed. */
        fun default(context: Context): TermuxFileAccess? {
            val app = context.applicationContext
            val environment = defaultTermuxEnvironment(app) ?: return null
            @Suppress("DEPRECATION")
            val storage = Environment.getExternalStorageDirectory()
            return TermuxFileAccess(app.filesDir, environment, storage)
        }
    }
}

/** The script that takes a received file or link, or null when the person has not created it. */
internal fun TermuxFileAccess.editorScript(): File? = File(home, TERMUX_FILE_EDITOR).takeIf { it.isFile }

internal fun TermuxFileAccess.urlOpenerScript(): File? = File(home, TERMUX_URL_OPENER).takeIf { it.isFile }

/** A file in the environment's home as scripts there name it. */
internal fun TermuxFileAccess.guestHomePath(file: File): String =
    "$TERMUX_GUEST_FILES_ROOT/home/" + file.relativeTo(home).path.replace(File.separatorChar, '/')
