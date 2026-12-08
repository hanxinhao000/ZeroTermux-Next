package dev.zerotermux.plugins

/**
 * The "works in" restrictions as display facts for the scope line the market row, the plugin
 * detail page and the import confirm share. [environments] and [runtimes] are each side's
 * labels already resolved for display; null means the plugin declares no restriction on that
 * side. Null comes back only when neither side restricts the plugin — the caller then shows
 * its "all environments" wording. A declared side that joins to nothing contributes no fact.
 */
internal fun pluginScopeFacts(
    environments: List<String>?,
    runtimes: List<String>?,
    separator: String,
): List<String>? =
    if (environments == null && runtimes == null) {
        null
    } else {
        listOfNotNull(environments, runtimes)
            .map { it.joinToString(separator) }
            .filter { it.isNotEmpty() }
    }
