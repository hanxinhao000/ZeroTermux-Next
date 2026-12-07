package io.zerotermux.next.plugins.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalConfiguration
import io.zerotermux.next.R
import io.zerotermux.next.common.stringResource
import io.zerotermux.next.plugins.LocalizedText
import io.zerotermux.next.plugins.PluginCallResult
import io.zerotermux.next.plugins.PluginResponse
import io.zerotermux.next.plugins.ScriptFailureKind

/**
 * Plugin text in the app's language: Chinese when the app runs in Chinese, English otherwise.
 * Catalog entries carry already-resolved strings in [LocalizedText.en] with a null [LocalizedText.zh].
 */
@Composable
internal fun LocalizedText.resolve(): String {
    val isZh = LocalConfiguration.current.locales[0]?.language?.startsWith("zh") == true
    return if (isZh) zh ?: en else en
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
    null -> stringResource(R.string.plugin_script_failed)
}
