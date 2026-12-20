package dev.zerotermux.plugins.data

import dev.zerotermux.environment.TermuxGuestPaths
import dev.zerotermux.environment.data.GuestLookup
import dev.zerotermux.environment.data.GuestPathLookup
import dev.zerotermux.plugins.TermuxScriptDirectory
import java.io.File

/** A script file of one of the directories, as a plugin lists it. */
internal data class TermuxScriptFile(val name: String, val size: Long)

/** The guest path of [directory], as the environment's shell sees it. */
internal fun guestDirectory(directory: TermuxScriptDirectory): String =
    "${TermuxGuestPaths.HOME}/${directory.homeRelative}"

/**
 * The regular files of [directory] in the environment at [environmentDir], sorted by name. The
 * lookup goes through [GuestPathLookup], so a name is listed only when it resolves to a regular
 * file inside the environment; a link that points out of it is not offered.
 */
internal fun listTermuxScripts(environmentDir: File, directory: TermuxScriptDirectory): List<TermuxScriptFile> {
    val lookup = GuestPathLookup(environmentDir)
    val guest = guestDirectory(directory)
    val folder = lookup.lookup(guest) as? GuestLookup.Existing ?: return emptyList()
    if (!folder.file.isDirectory) return emptyList()
    return (folder.file.list()?.toList() ?: emptyList())
        .filter { isScriptName(it) && directory.allows(it) }
        .sorted()
        .mapNotNull { name ->
            val found = lookup.lookup("$guest/$name") as? GuestLookup.Existing ?: return@mapNotNull null
            if (!found.file.isFile) null else TermuxScriptFile(name, found.file.length())
        }
}

/** The file named [name] in [directory] of the environment, when it resolves to a regular file. */
internal fun resolveTermuxScript(environmentDir: File, directory: TermuxScriptDirectory, name: String): File? {
    if (!isScriptName(name) || !directory.allows(name)) return null
    val found = GuestPathLookup(environmentDir).lookup("${guestDirectory(directory)}/$name")
    return (found as? GuestLookup.Existing)?.file?.takeIf { it.isFile }
}

/**
 * A single path component a plugin may name: no separators, no `.` or `..`, and no NUL. Names
 * that fail this never reach the file system, so a plugin cannot walk out of the directory.
 */
internal fun isScriptName(name: String): Boolean =
    name.isNotEmpty() && name != "." && name != ".." && '/' !in name && '\u0000' !in name
