package dev.zerotermux.environment

/**
 * The identity facts a guest's `/etc/os-release` declares, kept on [LinuxEnvironment] so
 * plugin manifests can match `environments` words against them (doc/plugins.md, plugin.json).
 * [id] is the `ID` value, lowercased; empty when the environment has no readable os-release
 * (plugins then only match manifests that omit `environments`). [idLike] is the space-separated
 * `ID_LIKE` words; [versionId] is `VERSION_ID` when present.
 */
internal data class OsReleaseInfo(
    val id: String,
    val idLike: List<String> = emptyList(),
    val versionId: String? = null,
) {
    companion object {
        /** An environment whose os-release could not be read; matches only `environments`-less plugins. */
        val EMPTY = OsReleaseInfo(id = "")

        /** The fixed identity a Termux environment reports; Termux ships no os-release file. */
        val TERMUX = OsReleaseInfo(id = "termux")
    }
}

private val OS_RELEASE_ASSIGNMENT = Regex("""^\s*([A-Za-z_][A-Za-z0-9_]*)\s*=\s*(.*?)\s*$""")

/**
 * Parses os-release text (the `KEY=value` format shared by `/etc/os-release` and
 * `/usr/lib/os-release`). Only `ID`, `ID_LIKE` and `VERSION_ID` are kept; values may be
 * double-quoted, single-quoted or bare, `#` comments are ignored, and `ID`/`ID_LIKE` words
 * are lowercased so matching never depends on the file's letter case.
 */
internal fun parseOsReleaseInfo(text: String): OsReleaseInfo {
    var id = ""
    var idLike = emptyList<String>()
    var versionId: String? = null
    for (line in text.lineSequence()) {
        if ('#' in line) continue
        val match = OS_RELEASE_ASSIGNMENT.find(line) ?: continue
        when (match.groupValues[1]) {
            "ID" -> id = unquote(match.groupValues[2]).lowercase()
            "ID_LIKE" -> idLike = unquote(match.groupValues[2])
                .split(Regex("\\s+"))
                .filter { it.isNotEmpty() }
                .map { it.lowercase() }
            "VERSION_ID" -> versionId = unquote(match.groupValues[2]).ifEmpty { null }
        }
    }
    return OsReleaseInfo(id = id, idLike = idLike, versionId = versionId)
}

/** Strips one layer of matching single or double quotes around an os-release value. */
private fun unquote(value: String): String {
    if (value.length >= 2 &&
        ((value.first() == '"' && value.last() == '"') ||
            (value.first() == '\'' && value.last() == '\''))
    ) {
        return value.substring(1, value.length - 1)
    }
    return value
}
