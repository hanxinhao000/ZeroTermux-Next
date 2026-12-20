package dev.zerotermux.runtime.data

import java.text.ParseException
import java.text.SimpleDateFormat
import java.util.Locale
import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener
import dev.zerotermux.runtime.ElfArchitecture
import dev.zerotermux.runtime.EmbeddedRootfs
import dev.zerotermux.runtime.LegacyBackupInspection
import dev.zerotermux.runtime.LegacySystemInfo

/** Entries inside the package, under the archived data/data/com.termux/files tree. */
internal const val TERMUX_USR_ENTRY = "data/data/com.termux/files/usr"
internal const val TERMUX_HOME_ENTRY = "data/data/com.termux/files/home"

/** The info file the original app writes next to usr/ and home/ when it creates a package. */
internal const val TERMUX_INFO_JSON_ENTRY = "data/data/com.termux/files/xinhao_system.infoJson"

// e_machine sits at byte 18 of the ELF header in both 32- and 64-bit objects.
private const val ELF_HEADER_MIN_SIZE = 20
private const val EM_386 = 3
private const val EM_ARM = 40
private const val EM_X86_64 = 62
private const val EM_AARCH64 = 183

/**
 * Architecture of the binaries a package carries, read from the ELF header's e_machine. Anything
 * that is not a recognizable ELF header reports Unknown instead of guessing, so the caller can
 * refuse the import (doc/runtime.md, Backup import and export).
 */
internal fun elfArchitecture(header: ByteArray): ElfArchitecture {
    if (header.size < ELF_HEADER_MIN_SIZE) return ElfArchitecture.Unknown
    val isElf = header[0] == 0x7F.toByte() && header[1] == 'E'.code.toByte() &&
        header[2] == 'L'.code.toByte() && header[3] == 'F'.code.toByte()
    val elfClass = header[4].toInt() and 0xFF
    val byteOrder = header[5].toInt() and 0xFF
    // EI_CLASS 1/2 and EI_DATA 1/2 are the only values ELF defines.
    if (!isElf || elfClass !in 1..2 || byteOrder !in 1..2) return ElfArchitecture.Unknown
    val first = header[18].toInt() and 0xFF
    val second = header[19].toInt() and 0xFF
    val machine = if (byteOrder == 1) first or (second shl 8) else (first shl 8) or second
    return when (machine) {
        EM_386 -> ElfArchitecture.X86
        EM_ARM -> ElfArchitecture.Arm
        EM_X86_64 -> ElfArchitecture.X86_64
        EM_AARCH64 -> ElfArchitecture.Arm64
        else -> ElfArchitecture.Unknown
    }
}

private const val ARCHIVE_FILES_ROOT = "data/data/com.termux/files"
private val HOME_PREFIX = "$TERMUX_HOME_ENTRY/"
private val USR_BIN_PREFIX = "$TERMUX_USR_ENTRY/bin/"
private val OS_RELEASE_PATHS = listOf("etc/os-release", "usr/lib/os-release")

/**
 * Reads what a legacy backup package can tell the import screen before anything is unpacked:
 * the name the original app recorded, rootfs images the package carries for its own PRoot
 * launchers, and the architecture of the Termux binaries. [entries] are archive paths in the
 * same stored form as [TERMUX_USR_ENTRY]; [readText] and [readBytes] return null for entries
 * that are missing or cannot be read that way. Returns null when the entries do not contain the
 * Termux usr/home tree at all.
 */
internal fun inspectBackup(
    entries: List<String>,
    readText: (String) -> String?,
    readBytes: (String) -> ByteArray?,
): LegacyBackupInspection? {
    val isBackup = entries.any {
        it == TERMUX_USR_ENTRY || it.startsWith("$TERMUX_USR_ENTRY/") ||
            it == TERMUX_HOME_ENTRY || it.startsWith("$TERMUX_HOME_ENTRY/")
    }
    if (!isBackup) return null
    val info = readText(TERMUX_INFO_JSON_ENTRY)?.let(::parseSystemInfo)
    return LegacyBackupInspection(
        systemName = info?.systemName,
        embeddedRootfs = findEmbeddedRootfs(entries, readText),
        usrBinArchitecture = usrBinElfArchitecture(entries, readBytes),
    )
}

/**
 * Parses xinhao_system.infoJson into the name the original app suggested and the optional
 * creation time. The file is a flat JSON object; a missing or non-string systemName, or a time
 * that is not a whole number, makes the whole file unusable (null) rather than guessed at.
 */
internal fun parseSystemInfo(json: String): LegacySystemInfo? {
    val fields = try {
        JSONTokener(json).nextValue() as? JSONObject
    } catch (_: JSONException) {
        null
    } ?: return null
    val systemName = fields.opt("systemName") as? String ?: return null
    val createdAt = when (val time = fields.opt("time")) {
        null -> null
        is Int, is Long -> (time as Number).toLong()
        is Number -> time.toDouble().takeIf { it % 1.0 == 0.0 }?.toLong() ?: return null
        // The original app writes "yyyy-MM-dd HH:mm:ss" in the device's zone.
        is String -> time.toLongOrNull() ?: parseOriginalTime(time) ?: return null
        else -> return null
    }
    return LegacySystemInfo(systemName, createdAt)
}

private fun parseOriginalTime(text: String): Long? {
    val format = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT).apply { isLenient = false }
    return try {
        format.parse(text)?.time
    } catch (_: ParseException) {
        null
    }
}

private fun findEmbeddedRootfs(
    entries: List<String>,
    readText: (String) -> String?,
): List<EmbeddedRootfs> {
    val entrySet = entries.toSet()
    val found = LinkedHashMap<String, EmbeddedRootfs>()

    entries.forEach { entry ->
        val relative = homeRelativePath(entry) ?: return@forEach
        if (!isLauncherScript(relative)) return@forEach
        val script = readText(entry) ?: return@forEach
        scriptRootfsPaths(script).forEach { runtimePath ->
            val archivePath = archivePathOf(runtimePath) ?: return@forEach
            if (!isPlausibleRootfs(archivePath, entrySet)) return@forEach
            found.putIfAbsent(archivePath, rootfsEntry(archivePath, fromScript = true, readText))
        }
    }

    val osReleaseDirs = LinkedHashSet<String>()
    entries.forEach { entry ->
        val relative = homeRelativePath(entry) ?: return@forEach
        val slash = relative.indexOf('/')
        if (slash <= 0) return@forEach
        val dir = relative.substring(0, slash)
        if (entrySet.contains("$HOME_PREFIX$dir/etc/os-release") ||
            entrySet.contains("$HOME_PREFIX$dir/usr/lib/os-release")
        ) {
            osReleaseDirs.add(dir)
        }
    }
    osReleaseDirs.forEach { dir ->
        val archivePath = "$HOME_PREFIX$dir"
        found.putIfAbsent(archivePath, rootfsEntry(archivePath, fromScript = false, readText))
    }
    return found.values.toList()
}

private fun homeRelativePath(entry: String): String? =
    if (entry.startsWith(HOME_PREFIX)) entry.substring(HOME_PREFIX.length) else null

/**
 * Candidate PRoot launchers: *.sh directly in home, and start*.sh in any subdirectory of home.
 * The content still has to prove it is a launcher; this only keeps obviously unrelated scripts
 * out of the parser.
 */
private fun isLauncherScript(relativePath: String): Boolean {
    if (!relativePath.endsWith(".sh")) return false
    val slash = relativePath.lastIndexOf('/')
    return slash < 0 || relativePath.substring(slash + 1).startsWith("start")
}

private val LINE_CONTINUATION = Regex("""\\\r?\n""")
private val EXPORT_COMMAND = Regex("""(?:^|[\s;&|()`])export[ \t]+([^\n;&|()]+)""")
// An argument is a run of quoted and bare segments; matching only the quoted part of
// -r "$A"x would silently drop the glued suffix the shell would have kept.
private const val ARG_VALUE = """(?:"(?:\\.|[^"\\])*"|'[^']*'|[^\s;&|()<>]+)"""
private val EXPORT_ASSIGNMENT = Regex("""([A-Za-z_]\w*)=($ARG_VALUE+)""")
private val SHORT_ROOTFS_ARG = Regex(
    """(?:^|[\s;&|()`])(?:-r)[ \t]+($ARG_VALUE+)"""
)
private val LONG_ROOTFS_ARG = Regex(
    """(?:^|[\s;&|()`])--rootfs=($ARG_VALUE+)"""
)
private val VARIABLE_REF = Regex("""\$(?:\{([A-Za-z_]\w*)\}|([A-Za-z_]\w*))""")
private const val MAX_EXPANSION_DEPTH = 8

/**
 * Resolves the rootfs paths a launch script hands to PRoot through -r or --rootfs=. Only the
 * simple forms are understood: export NAME=value assignments (optionally quoted) feed $NAME and
 * ${NAME} references, and the argument itself may be single- or double-quoted. Anything else —
 * command substitution, variables that were never exported, glued options, spaced long options —
 * stays unresolved and is rejected later by the archive checks.
 */
private fun scriptRootfsPaths(script: String): List<String> {
    val text = stripComments(
        LINE_CONTINUATION.replace(script.replace("\r\n", "\n"), "")
    )
    if (!text.contains("proot", ignoreCase = true)) return emptyList()
    val variables = linkedMapOf<String, String>()
    EXPORT_COMMAND.findAll(text).forEach { command ->
        EXPORT_ASSIGNMENT.findAll(command.groupValues[1]).forEach { assignment ->
            variables[assignment.groupValues[1]] = unquote(assignment.groupValues[2])
        }
    }
    val paths = mutableListOf<String>()
    SHORT_ROOTFS_ARG.findAll(text).forEach { paths += resolveArgument(it.groupValues[1], variables) }
    LONG_ROOTFS_ARG.findAll(text).forEach { paths += resolveArgument(it.groupValues[1], variables) }
    return paths
}

/**
 * Removes # comments the way the shell does: a # opens a comment at the start of a word (line
 * start or after whitespace and shell metacharacters) outside quotes; inside quotes and after a
 * backslash it is literal. Without this a commented-out launcher line would still count.
 */
private fun stripComments(text: String): String {
    val out = StringBuilder(text.length)
    var quote: Char? = null
    var atWordStart = true
    var i = 0
    while (i < text.length) {
        val c = text[i]
        val openQuote = quote
        when {
            openQuote != null -> {
                out.append(c)
                if (c == '\\' && openQuote == '"' && i + 1 < text.length) {
                    out.append(text[i + 1])
                    i++
                } else if (c == openQuote) {
                    quote = null
                }
            }
            c == '"' || c == '\'' -> {
                quote = c
                out.append(c)
                atWordStart = false
            }
            c == '\\' -> {
                out.append(c)
                if (i + 1 < text.length) {
                    out.append(text[i + 1])
                    i++
                }
                atWordStart = false
            }
            c == '#' && atWordStart -> {
                while (i < text.length && text[i] != '\n') i++
            }
            else -> {
                out.append(c)
                atWordStart = c.isWhitespace() || c in ";|&()<>"
            }
        }
        i++
    }
    return out.toString()
}

/** Strips one layer of matching quotes; escapes are only resolved inside double quotes. */
private fun unquote(raw: String): String = when {
    raw.length >= 2 && raw.first() == '"' && raw.last() == '"' ->
        unescapeDoubleQuoted(raw.substring(1, raw.length - 1))
    raw.length >= 2 && raw.first() == '\'' && raw.last() == '\'' ->
        raw.substring(1, raw.length - 1)
    else -> raw
}

private fun resolveArgument(raw: String, variables: Map<String, String>): String {
    val singleQuoted = raw.length >= 2 && raw.first() == '\'' && raw.last() == '\''
    val inner = unquote(raw)
    // Single quotes suppress expansion in the shell, so $NAME inside them stays literal.
    return if (singleQuoted) inner else expandVariables(inner, variables, 0)
}

/**
 * Inside double quotes the shell only treats backslash specially before $, `, " and \; every
 * other backslash stays literal.
 */
private fun unescapeDoubleQuoted(text: String): String {
    if ('\\' !in text) return text
    val out = StringBuilder(text.length)
    var i = 0
    while (i < text.length) {
        if (text[i] == '\\' && i + 1 < text.length && text[i + 1] in "\$`\"\\") {
            out.append(text[i + 1])
            i += 2
        } else {
            out.append(text[i])
            i++
        }
    }
    return out.toString()
}

private fun expandVariables(text: String, variables: Map<String, String>, depth: Int): String {
    if (depth >= MAX_EXPANSION_DEPTH || '$' !in text) return text
    return VARIABLE_REF.replace(text) { match ->
        val name = match.groupValues[1].ifEmpty { match.groupValues[2] }
        val value = variables[name]
        if (value == null) match.value else expandVariables(value, variables, depth + 1)
    }
}

/**
 * Maps an absolute path from the original app's data directory to the matching archive path:
 * the backup tar preserved the tree under /data/data/com.termux/files without its leading
 * slash. Paths outside that tree, or still relative after variable expansion, return null.
 */
private fun archivePathOf(runtimePath: String): String? {
    if (!runtimePath.startsWith("/")) return null
    val stripped = runtimePath.removePrefix("/").trimEnd('/')
    return stripped.takeUnless { it.isEmpty() || it.startsWith("/") }
}

/**
 * A -r path only counts when it lands strictly inside the archived files tree and actually has
 * entries. This rejects arguments of unrelated commands (rm -r, zip -r, ...) that happen to
 * look like paths, and the Termux usr/home roots themselves which are never a rootfs.
 */
private fun isPlausibleRootfs(archivePath: String, entrySet: Set<String>): Boolean {
    if (!archivePath.startsWith("$ARCHIVE_FILES_ROOT/")) return false
    if (archivePath == TERMUX_USR_ENTRY || archivePath == TERMUX_HOME_ENTRY) return false
    return entrySet.any { it == archivePath || it.startsWith("$archivePath/") }
}

private fun rootfsEntry(
    archivePath: String,
    fromScript: Boolean,
    readText: (String) -> String?,
): EmbeddedRootfs {
    var id: String? = null
    var versionId: String? = null
    var prettyName: String? = null
    for (relative in OS_RELEASE_PATHS) {
        val text = readText("$archivePath/$relative") ?: continue
        val fields = parseOsRelease(text)
        // etc/os-release is often a symlink to ../usr/lib/os-release; a link target read as
        // text has no fields, so only content that actually parses stops the fallback.
        if (fields.id != null || fields.versionId != null || fields.prettyName != null) {
            id = fields.id
            versionId = fields.versionId
            prettyName = fields.prettyName
            break
        }
    }
    return EmbeddedRootfs(archivePath, id, versionId, prettyName, fromScript)
}

private data class OsReleaseFields(val id: String?, val versionId: String?, val prettyName: String?)

/** Reads the three os-release fields the import screen shows; unrecognized content yields nulls. */
private fun parseOsRelease(text: String): OsReleaseFields {
    var id: String? = null
    var versionId: String? = null
    var prettyName: String? = null
    text.lineSequence().forEach { line ->
        val trimmed = line.trim()
        if (trimmed.isEmpty() || trimmed.startsWith("#")) return@forEach
        val separator = trimmed.indexOf('=')
        if (separator <= 0) return@forEach
        val key = trimmed.substring(0, separator).trim()
        val value = unquoteOsReleaseValue(trimmed.substring(separator + 1).trim())
        if (value.isEmpty()) return@forEach
        when (key) {
            "ID" -> id = value
            "VERSION_ID" -> versionId = value
            "PRETTY_NAME" -> prettyName = value
        }
    }
    return OsReleaseFields(id, versionId, prettyName)
}

private fun unquoteOsReleaseValue(value: String): String =
    if (value.length >= 2 &&
        ((value.first() == '"' && value.last() == '"') ||
            (value.first() == '\'' && value.last() == '\''))
    ) {
        value.substring(1, value.length - 1)
    } else {
        value
    }

/**
 * The architecture every readable ELF directly under usr/bin agrees on; archive order
 * decides nothing. Samples that disagree report Unknown — a mixed package must not be
 * judged by whichever member the scan reached first. Entries [readBytes] cannot read
 * and non-ELF files are skipped, as before; the caller only needs enough leading bytes
 * for the ELF header.
 */
private fun usrBinElfArchitecture(
    entries: List<String>,
    readBytes: (String) -> ByteArray?,
): ElfArchitecture = agreedElfArchitecture(
    entries.asSequence()
        .filter { it.startsWith(USR_BIN_PREFIX) }
        .filter {
            val name = it.removePrefix(USR_BIN_PREFIX)
            name.isNotEmpty() && '/' !in name
        }
        .mapNotNull { readBytes(it)?.let(::elfArchitecture) },
)

/**
 * The one architecture every recognizable ELF header agrees on; Unknown when they
 * disagree or none read — the caller's "cannot tell" answer, which never refuses.
 */
internal fun agreedElfArchitecture(architectures: Sequence<ElfArchitecture>): ElfArchitecture {
    var agreed: ElfArchitecture? = null
    for (architecture in architectures) {
        if (architecture == ElfArchitecture.Unknown) continue
        when {
            agreed == null -> agreed = architecture
            agreed != architecture -> return ElfArchitecture.Unknown
        }
    }
    return agreed ?: ElfArchitecture.Unknown
}

internal const val MANIFEST_FILE_NAME = "zerotermux-next.json"
