package dev.zerotermux.environment.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.dp
import dev.zerotermux.R
import dev.zerotermux.common.ChoiceRow
import dev.zerotermux.common.stringResource
import dev.zerotermux.environment.EnvironmentFailure
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.PluginRuntimeRef
import dev.zerotermux.environment.RuntimeChecks
import dev.zerotermux.environment.RuntimeSupport
import dev.zerotermux.environment.SuStep
import dev.zerotermux.environment.ROOTFS_RUNTIMES
import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.environment.allows
import dev.zerotermux.common.keepTogether

/**
 * Picks the runtime of a rootfs environment, when creating it and when editing it. Each option opens
 * with whether it needs root on a line of its own, since every name reads like a tool that needs
 * root, then says what it trades. chroot-ng carries an "Experimental" tag. A runtime that can't run here, on
 * this device or for this environment's package, stays listed but dimmed with the reason in that
 * first line.
 */
@Composable
internal fun RuntimeChoice(
    selected: RuntimeKind,
    onSelect: (RuntimeKind) -> Unit,
    /** Whether debug tools let chroot environments move back; chroot's text then leaves out that it cannot. */
    chrootCanLeave: Boolean,
    checks: RuntimeChecks,
    /** Runtimes the environment's package declared; null allows all of them. */
    declared: Set<RuntimeKind>?,
    /** Asks the device for root when the chroot option is tapped while unasked or refused. */
    onRequestRoot: () -> Unit = {},
    /** Runtimes enabled plugins provide; each appears as its own row after the built-in ones. */
    pluginRuntimes: List<PluginRuntimeOption> = emptyList(),
    /** The plugin runtime currently picked; picking a built-in row clears it through [onSelectPlugin]. */
    selectedPlugin: PluginRuntimeRef? = null,
    onSelectPlugin: (PluginRuntimeRef?) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    Column(modifier.rowBleed().selectableGroup()) {
        ROOTFS_RUNTIMES.forEach { runtime ->
            // A package that leaves the runtime out reads the same as an environment the check rejects.
            val support = checks.of(runtime).takeIf { declared.allows(runtime) } ?: RuntimeSupport.EnvironmentUnsupported
            // Unasked, refused and failed chroot stay tappable: the tap itself is the root request.
            val askable = support == RuntimeSupport.Unasked ||
                support == RuntimeSupport.RootRefused || support == RuntimeSupport.RootFailed
            // Keep chroot selectable when a root manager needs a grant, without firing su on tap.
            val available = support == RuntimeSupport.Supported ||
                askable ||
                support is RuntimeSupport.RootManagerGrantRequired
            val root = runtimeSupportText(runtime, support)
            ChoiceRow(
                label = stringResource(runtime.choiceLabel),
                selected = runtime == selected && selectedPlugin == null,
                onClick = {
                    onSelect(runtime)
                    onSelectPlugin(null)
                    if (runtime == RuntimeKind.Chroot && askable) {
                        onRequestRoot()
                    }
                },
                supporting = root + "\n" + stringResource(runtime.description(chrootCanLeave)),
                tag = if (runtime == RuntimeKind.ChrootNg) stringResource(R.string.runtime_experimental) else null,
                enabled = available,
            )
        }
        pluginRuntimes.forEach { option ->
            ChoiceRow(
                label = option.name,
                selected = selectedPlugin == option.ref,
                onClick = { onSelectPlugin(option.ref) },
                supporting = stringResource(R.string.runtime_plugin_provided, option.pluginName),
            )
        }
    }
}

/** A plugin-provided runtime as the creation flow lists it: resolved names, ready to draw. */
internal data class PluginRuntimeOption(
    val ref: PluginRuntimeRef,
    val name: String,
    val pluginName: String,
)

private fun RuntimeKind.description(chrootCanLeave: Boolean): Int = when (this) {
    RuntimeKind.PRoot -> R.string.runtime_proot_body
    RuntimeKind.ChrootNg -> R.string.runtime_chroot_ng_body
    RuntimeKind.Chroot -> if (chrootCanLeave) R.string.runtime_chroot_body_switchable else R.string.runtime_chroot_body
    RuntimeKind.Avf, RuntimeKind.Termux, RuntimeKind.Plugin -> error("$this is not a rootfs runtime")
}

/**
 * List rows carry their own 16 dp inset. Reaching 16 dp past the column on each side puts their
 * content in line with the headings and fields of a form that has no inset of its own.
 */
internal fun Modifier.rowBleed(): Modifier = layout { measurable, constraints ->
    val bleed = 16.dp.roundToPx()
    val wide = constraints.copy(
        minWidth = constraints.minWidth + bleed * 2,
        maxWidth = constraints.maxWidth + bleed * 2,
    )
    val placeable = measurable.measure(wide)
    layout(placeable.width - bleed * 2, placeable.height) { placeable.place(-bleed, 0) }
}

/**
 * The line that says whether a runtime needs root and, when it can't run, why. The runtime choice
 * and a start that a check stopped use the same words, so a failure points back to the choice.
 */
@Composable
internal fun runtimeSupportText(runtime: RuntimeKind, support: RuntimeSupport): String {
    // A root manager that hides su until it grants is named, so people know where to go.
    if (support is RuntimeSupport.RootManagerGrantRequired) {
        return stringResource(R.string.runtime_root_grant_in_manager, keepTogether(support.managerName))
    }
    val needsRoot = runtime == RuntimeKind.Chroot
    return stringResource(when (support) {
        RuntimeSupport.Supported -> if (needsRoot) R.string.runtime_root else R.string.runtime_no_root
        RuntimeSupport.Checking ->
            if (needsRoot) R.string.runtime_root_checking else R.string.runtime_checking
        RuntimeSupport.Unasked -> R.string.runtime_root_request
        RuntimeSupport.RootRefused -> R.string.runtime_root_refused
        RuntimeSupport.RootFailed -> R.string.runtime_root_failed
        is RuntimeSupport.RootManagerGrantRequired, RuntimeSupport.NotRooted -> R.string.runtime_root_missing
        RuntimeSupport.DeviceUnsupported ->
            if (needsRoot) R.string.runtime_root_device_unsupported else R.string.runtime_no_root_device_unsupported
        RuntimeSupport.EnvironmentUnsupported ->
            if (needsRoot) R.string.runtime_root_environment_unsupported else R.string.runtime_no_root_environment_unsupported
    })
}

/** The message an install failure maps to; shared by the environment card and install progress. */
internal val EnvironmentFailure.Install.failureLabel: Int
    get() = when (this) {
        EnvironmentFailure.Install.NoNetwork -> R.string.failure_install_no_network
        EnvironmentFailure.Install.Download -> R.string.failure_install_download
        EnvironmentFailure.Install.Verify -> R.string.failure_install_verify
        EnvironmentFailure.Install.Space -> R.string.failure_install_space
        EnvironmentFailure.Install.Files -> R.string.failure_install_files
    }

/**
 * Whether a runtime check failed while restoring file ownership rather than while asking for
 * or launching through su; su ran for those, so they are not a refused root request and get
 * their own wording. Non-composable so unit tests can check the decision.
 */
internal fun EnvironmentFailure.RuntimeCheck.isOwnershipRestore(): Boolean =
    su?.step == SuStep.Ownership

/**
 * The failure line a failed environment shows, from the check or download that stopped it: a
 * plugin script's own error when it gave one, the category copy otherwise.
 */
@Composable
internal fun LinuxEnvironment.failureMessage(): String = when (val failure = failure) {
    is EnvironmentFailure.RuntimeCheck ->
        if (failure.isOwnershipRestore()) {
            stringResource(R.string.failure_ownership_restore)
        } else {
            runtimeSupportText(runtime, failure.support)
        }
    is EnvironmentFailure.PluginScript ->
        failure.message?.takeIf { it.isNotBlank() } ?: stringResource(R.string.failure_plugin_script)
    is EnvironmentFailure.Install -> stringResource(failure.failureLabel)
    EnvironmentFailure.PluginUnavailable -> stringResource(R.string.failure_plugin_unavailable)
    EnvironmentFailure.Storage -> stringResource(R.string.failure_storage)
    is EnvironmentFailure.Delete -> stringResource(when (failure) {
        EnvironmentFailure.Delete.Sessions -> R.string.failure_delete_sessions
        EnvironmentFailure.Delete.Mounts -> R.string.failure_delete_mounts
        EnvironmentFailure.Delete.Files -> R.string.failure_delete_files
    })
    null -> stringResource(R.string.mock_start_failure)
}
