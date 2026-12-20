package dev.zerotermux.environment.data

import android.content.Context
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.RuntimeKind
import java.io.File

/**
 * The Termux environment that outside callers (plugins, boot scripts, external intents) act
 * in: the one whose session was used most recently. There is no setting for it. Null when no
 * Termux environment has ever had a session, and the callers then refuse the request.
 */
internal fun defaultTermuxEnvironment(environments: List<LinuxEnvironment>): LinuxEnvironment? =
    environments
        .filter { it.runtime == RuntimeKind.Termux && it.lastUsedAt != null }
        .maxByOrNull { it.lastUsedAt ?: 0L }

/** The directory of the default Termux environment, or null when there is none or the records are unreadable. */
internal fun defaultTermuxEnvironmentDir(context: Context): File? {
    val preferences = context.getSharedPreferences("environments", Context.MODE_PRIVATE)
    val records = readEnvironmentRecords(preferences) as? EnvironmentRecords.Loaded ?: return null
    val environment = defaultTermuxEnvironment(records.environments) ?: return null
    return termuxEnvDir(context.filesDir, environment.id)
}
