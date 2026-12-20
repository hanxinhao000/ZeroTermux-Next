package dev.zerotermux.files.data

import android.content.Context
import android.os.Environment
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.environment.data.EnvironmentRecords
import dev.zerotermux.environment.data.readEnvironmentRecords
import dev.zerotermux.environment.data.termuxEnvDir
import dev.zerotermux.environment.data.termuxHomeDir
import dev.zerotermux.environment.data.termuxPrefixDir
import dev.zerotermux.files.TERMUX_FILE_EDITOR
import dev.zerotermux.files.TERMUX_GUEST_FILES_ROOT
import dev.zerotermux.files.TERMUX_URL_OPENER
import java.io.File
import java.io.IOException
import java.util.Properties

/** The property that removes the share receiver from the system's share sheet. */
internal const val DISABLE_FILE_SHARE_RECEIVER = "disable-file-share-receiver"

/** The property that removes the view receiver from the system's open-with list. */
internal const val DISABLE_FILE_VIEW_RECEIVER = "disable-file-view-receiver"

private const val GUEST_STORAGE_ROOT = "/storage/emulated/0"

/**
 * The Termux environment that outside callers act on: `termux-open`, the share receiver and the
 * files content provider carry no environment of their own, and the official app has just one.
 * It is the installed Termux environment used most recently, the earliest created on a tie.
 */
internal fun defaultTermuxEnvironment(
    records: List<LinuxEnvironment>,
    installed: (Long) -> Boolean,
): LinuxEnvironment? = records
    .filter { it.runtime == RuntimeKind.Termux && installed(it.id) }
    .sortedWith(compareByDescending<LinuxEnvironment> { it.lastUsedAt ?: Long.MIN_VALUE }.thenBy { it.id })
    .firstOrNull()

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

    /** Whether the environment's `allow-external-apps` property is true. */
    fun externalAppsAllowed(): Boolean = termuxBooleanProperty(home, "allow-external-apps", default = false)

    /** Whether the environment's property [key] disables a receiver; a missing or invalid value does not. */
    fun disabled(key: String): Boolean = termuxBooleanProperty(home, key, default = false)

    companion object {
        /** The environment outside callers act on, or null when no Termux environment is installed. */
        fun default(context: Context): TermuxFileAccess? {
            val app = context.applicationContext
            val preferences = app.getSharedPreferences("environments", Context.MODE_PRIVATE)
            val records = (readEnvironmentRecords(preferences) as? EnvironmentRecords.Loaded)?.environments
                ?: return null
            val environment = defaultTermuxEnvironment(records) { termuxPrefixDir(app.filesDir, it).isDirectory }
                ?: return null
            @Suppress("DEPRECATION")
            val storage = Environment.getExternalStorageDirectory()
            return TermuxFileAccess(app.filesDir, environment, storage)
        }
    }
}

/**
 * A boolean in `~/.termux/termux.properties`, or `~/.config/termux/termux.properties` when the
 * first is not a file, as the official app reads them. Only `true` and `false` count; anything
 * else, or no file, is [default].
 */
internal fun termuxBooleanProperty(home: File, key: String, default: Boolean): Boolean {
    val file = listOf(".termux/termux.properties", ".config/termux/termux.properties")
        .map { File(home, it) }
        .firstOrNull { it.isFile }
        ?: return default
    val properties = Properties()
    try {
        file.inputStream().use { properties.load(it) }
    } catch (_: IOException) {
        return default
    } catch (_: IllegalArgumentException) {
        return default
    }
    return when (properties.getProperty(key)?.lowercase()) {
        "true" -> true
        "false" -> false
        else -> default
    }
}

/** The script that takes a received file or link, or null when the person has not created it. */
internal fun TermuxFileAccess.editorScript(): File? = File(home, TERMUX_FILE_EDITOR).takeIf { it.isFile }

internal fun TermuxFileAccess.urlOpenerScript(): File? = File(home, TERMUX_URL_OPENER).takeIf { it.isFile }

/** A file in the environment's home as scripts there name it. */
internal fun TermuxFileAccess.guestHomePath(file: File): String =
    "$TERMUX_GUEST_FILES_ROOT/home/" + file.relativeTo(home).path.replace(File.separatorChar, '/')
