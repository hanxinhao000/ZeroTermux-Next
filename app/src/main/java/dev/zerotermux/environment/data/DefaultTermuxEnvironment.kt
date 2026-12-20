package dev.zerotermux.environment.data

import android.content.Context
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.RuntimeKind
import java.io.File

/**
 * The Termux environment that outside callers (plugins, boot scripts, external intents, `termux-open`,
 * the share receiver, the files provider) act in: they carry no environment of their own and the
 * official app has just one. It is the installed Termux environment used most recently, the earliest
 * created on a tie. There is no setting for it. Null when no Termux environment is installed, and the
 * callers then refuse the request.
 */
internal fun defaultTermuxEnvironment(
    records: List<LinuxEnvironment>,
    installed: (Long) -> Boolean,
): LinuxEnvironment? = records
    .filter { it.runtime == RuntimeKind.Termux && installed(it.id) }
    .sortedWith(compareByDescending<LinuxEnvironment> { it.lastUsedAt ?: Long.MIN_VALUE }.thenBy { it.id })
    .firstOrNull()

/** [defaultTermuxEnvironment] over the stored records, or null when there is none or the records are unreadable. */
internal fun defaultTermuxEnvironment(context: Context): LinuxEnvironment? {
    val app = context.applicationContext
    val preferences = app.getSharedPreferences("environments", Context.MODE_PRIVATE)
    val records = (readEnvironmentRecords(preferences) as? EnvironmentRecords.Loaded)?.environments ?: return null
    return defaultTermuxEnvironment(records) { termuxPrefixDir(app.filesDir, it).isDirectory }
}

/** The directory of the default Termux environment, or null when there is none. */
internal fun defaultTermuxEnvironmentDir(context: Context): File? =
    defaultTermuxEnvironment(context)?.let { termuxEnvDir(context.applicationContext.filesDir, it.id) }
