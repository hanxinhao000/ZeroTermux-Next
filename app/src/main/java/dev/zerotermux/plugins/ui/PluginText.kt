package dev.zerotermux.plugins.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalConfiguration
import dev.zerotermux.R
import dev.zerotermux.common.facts
import dev.zerotermux.common.keepTogether
import dev.zerotermux.common.stringResource
import dev.zerotermux.plugins.LocalizedText
import dev.zerotermux.plugins.PluginCallResult
import dev.zerotermux.plugins.PluginResponse
import dev.zerotermux.plugins.ScriptFailureKind
import dev.zerotermux.plugins.pluginScopeFacts

/**
 * Plugin text in the app's language: Chinese when the app runs in Chinese, English otherwise.
 * Catalog entries carry already-resolved strings in [LocalizedText.en] with a null [LocalizedText.zh].
 */
@Composable
internal fun LocalizedText.resolve(): String {
    val isZh = LocalConfiguration.current.locales[0]?.language?.startsWith("zh") == true
    return if (isZh) zh ?: en else en
}

/**
 * The "works in" scope as one line, shared by the market row, the plugin detail page and the
 * import confirm: only the restrictions the plugin declares are named — each side's labels
 * joined by the list separator, the sides joined as facts. "All environments" appears only
 * when neither side restricts the plugin.
 */
@Composable
internal fun pluginScopeText(environments: List<String>?, runtimes: List<String>?): String {
    // Each name stays whole ("Debian 13"); a long list may only wrap between names.
    val parts = pluginScopeFacts(
        environments?.map(::keepTogether),
        runtimes?.map(::keepTogether),
        stringResource(R.string.list_separator),
    )
    return if (parts == null) {
        stringResource(R.string.all_environments)
    } else {
        facts(*parts.toTypedArray())
    }
}

/** What a plugin script answered, as one line of text; empty when it answered nothing usable. */
@Composable
internal fun pluginResponseText(response: PluginResponse): String =
    if (response.ok) {
        response.text ?: response.message.orEmpty()
    } else {
        response.error ?: stringResource(R.string.plugin_script_failed)
    }

/** The person's text for a failed call: the script's own message when it gave one. */
@Composable
internal fun pluginCallError(result: PluginCallResult.Failed): String =
    result.message ?: scriptFailureText(result.kind)

/** One line of text for any call outcome, for places that show the result outside a panel. */
@Composable
internal fun pluginResultText(result: PluginCallResult): String = when (result) {
    is PluginCallResult.Responded -> when {
        !result.response.ok -> result.response.error ?: stringResource(R.string.plugin_script_failed)
        result.response.message != null -> result.response.message
        else -> pluginResponseText(result.response).ifEmpty { stringResource(R.string.plugin_done) }
    }
    is PluginCallResult.Failed -> pluginCallError(result)
    PluginCallResult.Unsupported -> stringResource(R.string.plugin_script_unsupported)
}

/** The fallback text per failure kind, for when the script itself said nothing. */
@Composable
internal fun scriptFailureText(kind: ScriptFailureKind?): String = when (kind) {
    ScriptFailureKind.Timeout -> stringResource(R.string.plugin_script_timeout)
    ScriptFailureKind.OutputTooLarge -> stringResource(R.string.plugin_script_output)
    ScriptFailureKind.ExitCode -> stringResource(R.string.plugin_script_exit)
    ScriptFailureKind.InvalidJson, ScriptFailureKind.MissingOk ->
        stringResource(R.string.plugin_script_invalid)
    ScriptFailureKind.EarlyExit -> stringResource(R.string.plugin_script_early_exit)
    null -> stringResource(R.string.plugin_script_failed)
}
